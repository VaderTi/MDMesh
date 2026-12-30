package com.mdmesh.projectionprobe;

import android.app.Activity;
import android.app.KeyguardManager;
import android.app.admin.DevicePolicyManager;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.media.projection.MediaProjectionManager;
import android.os.Bundle;
import android.util.Log;
import android.widget.TextView;
import java.io.IOException;
import java.util.concurrent.TimeUnit;

/** Local capability check. No network, frame capture, token storage or device administration. */
public final class ProbeActivity extends Activity {
    private static final String TAG = "MDMeshProbe";

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        TextView message = new TextView(this);
        message.setGravity(android.view.Gravity.CENTER);
        message.setText("MDMesh • Проверка демонстрации\n\nКадры не записываются и не передаются.");
        setContentView(message);
        if (state != null) return;
        boolean locked = getSystemService(KeyguardManager.class).isKeyguardLocked();
        boolean blocked = getSystemService(DevicePolicyManager.class).getScreenCaptureDisabled(null);
        Intent dialog = getSystemService(MediaProjectionManager.class).createScreenCaptureIntent();
        Log.i(TAG, "locked=" + locked + " policyBlocked=" + blocked);
        if (getIntent().getBooleanExtra("synthetic", false)) {
            message.setText("MDMesh • Локальная проверка H.264\nТолько синтетические кадры");
            new Thread(() -> {
                for (int[] size : new int[][] {{720, 1600}, {1080, 2424}}) {
                    try {
                        benchmark(size[0], size[1]);
                    } catch (IOException | RuntimeException error) {
                        Log.e(TAG, "Encoder failure", error);
                    }
                }
                runOnUiThread(this::finish);
            }).start();
            return;
        }
        for (MediaCodecInfo codec : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (!codec.isEncoder() || codec.isAlias() || !codec.isHardwareAccelerated()) continue;
            for (String type : codec.getSupportedTypes()) {
                if (!MediaFormat.MIMETYPE_VIDEO_AVC.equalsIgnoreCase(type)) continue;
                MediaCodecInfo.VideoCapabilities video = codec.getCapabilitiesForType(type).getVideoCapabilities();
                Log.i(TAG, codec.getName() + " 720x1600@30=" + video.areSizeAndRateSupported(720, 1600, 30)
                        + " 1080x2424@30=" + video.areSizeAndRateSupported(1080, 2424, 30));
            }
        }
        if (locked || blocked) {
            finish();
            return;
        }
        try {
            startActivityForResult(dialog, 1);
            Log.i(TAG, "dialog=true");
        } catch (ActivityNotFoundException | SecurityException unavailable) {
            Log.w(TAG, "dialog=false", unavailable);
            finish();
        }
    }

    // Feed generated YUV images, discard every packet and include drain time in the result.
    private static void benchmark(int width, int height) throws IOException {
        MediaFormat format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, 30);
        format.setInteger(MediaFormat.KEY_BIT_RATE, width == 720 ? 2500000 : 5000000);
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        String name = new MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(format);
        if (name == null) throw new IllegalStateException("No flexible YUV encoder");
        MediaCodec codec = MediaCodec.createByCodecName(name);
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            codec.start();
            byte[] frame = new byte[width * height * 3 / 2];
            java.util.Arrays.fill(frame, (byte) 128);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            int sent = 0, received = 0;
            long start = System.nanoTime();
            boolean ended = false;
            while (!ended && System.nanoTime() - start < TimeUnit.SECONDS.toNanos(12)) {
                if (sent < 150) {
                    int slot = codec.dequeueInputBuffer(5000);
                    if (slot >= 0) {
                        int row = (sent * 16) % (height - 16);
                        java.util.Arrays.fill(frame, row * width, (row + 16) * width, (byte) (sent + 16));
                        codec.getInputBuffer(slot).put(frame);
                        codec.queueInputBuffer(slot, 0, frame.length, sent * 1000000L / 30,
                                sent == 149 ? MediaCodec.BUFFER_FLAG_END_OF_STREAM : 0);
                        sent++;
                    }
                }
                int output = codec.dequeueOutputBuffer(info, 2000);
                if (output >= 0) {
                    if (info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) received++;
                    ended = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    codec.releaseOutputBuffer(output, false);
                }
            }
            long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            Log.i(TAG, name + " synthetic " + width + "x" + height + " frames=" + received
                    + " ms=" + ms + " eos=" + ended);
        } finally {
            codec.release();
        }
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        Log.i(TAG, "dialogApproved=" + (resultCode == RESULT_OK));
        finish();
    }
}
