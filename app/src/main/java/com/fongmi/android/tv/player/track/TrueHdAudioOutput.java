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

import java.util.Locale;

public final class TrueHdAudioOutput {

    private static final String TAG = "TrueHdAudioOutput";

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
}
