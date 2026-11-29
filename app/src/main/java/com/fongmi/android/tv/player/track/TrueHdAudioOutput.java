package com.fongmi.android.tv.player.track;

import android.content.Context;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.exoplayer.audio.AudioSink;
import androidx.media3.exoplayer.audio.ForwardingAudioSink;

import java.io.BufferedReader;
import java.io.FileReader;
import java.io.IOException;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class TrueHdAudioOutput {

    private static final String TAG = "TrueHdAudioOutput";
    private static final Pattern HDMI_PCM_CHANNELS =
            Pattern.compile("(?m)^\\s*PCM,\\s*(\\d+)\\s*ch\\b");
    private static final String[] HDMI_AUDIO_CAP_PATHS = {
            "/sys/class/amhdmitx/amhdmitx0/aud_cap",
            "/sys/class/amhdmitx/amhdmitx1/aud_cap"
    };

    public enum Stage {
        PASSTHROUGH,
        FFMPEG_PCM,
        FFMPEG_PCM_2_0,
        OTHER_TRACK
    }

    private volatile Stage stage = Stage.PASSTHROUGH;

    public void reset() {
        stage = Stage.PASSTHROUGH;
    }

    public void setStage(Stage stage) {
        this.stage = stage;
    }

    public void useFfmpegPcm() {
        if (stage != Stage.PASSTHROUGH) return;
        stage = Stage.FFMPEG_PCM;
        Log.i(TAG, "event=trueHdFfmpegPcmSelected");
    }

    public void onFfmpegPcmReady(Context context) {
        if (stage != Stage.PASSTHROUGH && stage != Stage.FFMPEG_PCM) return;
        int maxChannels = getMaxPcmChannelCount(context);
        Stage next = maxChannels > 0 && maxChannels <= 2
                ? Stage.FFMPEG_PCM_2_0
                : Stage.FFMPEG_PCM;
        if (stage == next) return;
        stage = next;
        Log.i(TAG, "event=trueHdFfmpegPcmReady stage=" + next
                + " maxPcmChannels=" + maxChannels);
    }

    public Stage getStage() {
        return stage;
    }

    public boolean isFallbackActive() {
        return stage != Stage.PASSTHROUGH;
    }

    public boolean isFfmpegPcm() {
        return stage == Stage.FFMPEG_PCM || stage == Stage.FFMPEG_PCM_2_0;
    }

    public boolean rejectsTrueHd() {
        return stage != Stage.PASSTHROUGH;
    }

    public boolean isStereoOnly() {
        return stage == Stage.FFMPEG_PCM_2_0;
    }

    public AudioSink wrap(AudioSink sink, Context context) {
        return new PolicyAudioSink(sink, this, context);
    }

    public static boolean isTrueHd(@Nullable Format format) {
        if (format == null) return false;
        if (format.pcmEncoding == C.ENCODING_DOLBY_TRUEHD) return true;
        if (MimeTypes.AUDIO_TRUEHD.equals(format.sampleMimeType)) return true;
        return format.codecs != null && format.codecs.toLowerCase(Locale.ROOT).contains("truehd");
    }

    private static final class PolicyAudioSink extends ForwardingAudioSink {

        private final TrueHdAudioOutput policy;
        private final Context context;

        private PolicyAudioSink(AudioSink sink, TrueHdAudioOutput policy, Context context) {
            super(sink);
            this.policy = policy;
            this.context = context;
        }

        @Override
        public boolean supportsFormat(Format format) {
            return getFormatSupport(format) != AudioSink.SINK_FORMAT_UNSUPPORTED;
        }

        @Override
        public int getFormatSupport(Format format) {
            if (policy.rejectsTrueHd() && isTrueHd(format)) {
                return AudioSink.SINK_FORMAT_UNSUPPORTED;
            }
            maybeUseStereoDownmix(format);
            if (policy.isStereoOnly()
                    && (format.pcmEncoding == C.ENCODING_PCM_16BIT
                    || format.pcmEncoding == C.ENCODING_PCM_FLOAT)
                    && format.channelCount > 2) {
                // Float output bypasses custom AudioProcessors in this Media3 build.
                if (format.pcmEncoding == C.ENCODING_PCM_FLOAT
                        || (format.channelCount != 6
                        && format.channelCount != 8)) {
                    return AudioSink.SINK_FORMAT_UNSUPPORTED;
                }
                Format stereo = format.buildUpon()
                        .setChannelCount(2)
                        .setChannelMask(Format.NO_VALUE)
                        .build();
                return super.getFormatSupport(stereo);
            }
            return super.getFormatSupport(format);
        }

        private void maybeUseStereoDownmix(Format format) {
            if (policy.getStage() != TrueHdAudioOutput.Stage.FFMPEG_PCM
                    || format.pcmEncoding != C.ENCODING_PCM_16BIT
                    || format.channelCount <= 2) {
                return;
            }
            int maxChannels = getMaxPcmChannelCount(context);
            if (maxChannels <= 0 || maxChannels > 2) return;
            policy.setStage(TrueHdAudioOutput.Stage.FFMPEG_PCM_2_0);
            Log.i(TAG, "event=trueHdStereoOutput maxPcmChannels=" + maxChannels
                    + " inputChannels=" + format.channelCount);
        }
    }

    private static int getMaxPcmChannelCount(Context context) {
        int hdmiPcmChannels = getAmlogicHdmiPcmChannelCount();
        if (hdmiPcmChannels > 0) return hdmiPcmChannels;
        AudioManager manager = context.getSystemService(AudioManager.class);
        if (manager == null) return -1;
        int maxChannels = 0;
        for (AudioDeviceInfo device : manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            for (int channelCount : device.getChannelCounts()) {
                maxChannels = Math.max(maxChannels, channelCount);
            }
        }
        return maxChannels;
    }

    private static int getAmlogicHdmiPcmChannelCount() {
        for (String path : HDMI_AUDIO_CAP_PATHS) {
            String hpd = readSysfs(path.replace("aud_cap", "hpd_state"));
            if (hpd != null && !"1".equals(hpd.trim())) continue;
            int channels = parseHdmiPcmChannelCount(readSysfs(path));
            if (channels > 0) return channels;
        }
        return -1;
    }

    static int parseHdmiPcmChannelCount(@Nullable String capabilities) {
        if (capabilities == null) return -1;
        Matcher matcher = HDMI_PCM_CHANNELS.matcher(capabilities);
        if (!matcher.find()) return -1;
        try {
            return Integer.parseInt(matcher.group(1));
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    private static String readSysfs(String path) {
        try (BufferedReader reader = new BufferedReader(new FileReader(path))) {
            StringBuilder text = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                if (text.length() > 0) text.append('\n');
                text.append(line);
            }
            return text.toString();
        } catch (IOException | SecurityException ignored) {
            return null;
        }
    }
}
