package com.ahmed.reelscutterstudio;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

public class SoundEffects {

    /**
     * Generates a 100% non-musical organic paper-whoosh + soft wooden settle cue
     * as 16-bit interleaved PCM samples ready for direct mixing into the MP4 audio track.
     */
    public static short[] generateNonMusicalShrinkCuePcm(float durationSec, int sampleRate, int channelCount) {
        int safeRate = Math.max(8000, sampleRate);
        int safeChannels = Math.max(1, Math.min(2, channelCount));
        int frames = Math.max(800, (int) (safeRate * durationSec));
        short[] out = new short[frames * safeChannels];

        // Deterministic PRNG + 2-pole low-pass filter for warm paper/air whoosh (no musical pitch)
        long seed = 0x5DEECE66DL;
        float lp1 = 0f;
        float lp2 = 0f;

        for (int i = 0; i < frames; i++) {
            float progress = (float) i / (float) frames;
            float t = (float) i / (float) safeRate;

            // Smooth attack-decay envelope peaking around 28% of duration
            float attack = Math.min(1f, progress / 0.18f);
            float decay = (float) Math.exp(-5.2f * Math.max(0f, progress - 0.14f));
            float env = attack * decay;

            // White noise via LCG
            seed = (seed * 25214903917L + 11L) & ((1L << 48) - 1);
            float white = ((seed >>> 16) / (float) (1L << 31)) - 1.0f;

            // Sweeping low-pass cutoff (warm air movement, zero musical notes)
            float cutoff = 0.04f + 0.16f * (float) Math.sin(Math.PI * Math.min(1f, progress * 1.15f));
            lp1 += cutoff * (white - lp1);
            lp2 += cutoff * (lp1 - lp2);

            // Subtle low-frequency wooden settle thump at start
            float thumpEnv = (float) Math.exp(-26.0f * progress);
            float thump = (float) Math.sin(2.0 * Math.PI * 95.0 * t) * thumpEnv * 0.28f;

            float mixed = (lp2 * 1.45f * env + thump) * 0.48f;
            mixed = Math.max(-0.92f, Math.min(0.92f, mixed));
            short s = (short) (mixed * Short.MAX_VALUE);

            for (int c = 0; c < safeChannels; c++) {
                out[i * safeChannels + c] = s;
            }
        }
        return out;
    }

    public static File generateNonMusicalShrinkCueWav(File outFile, float durationSec) throws Exception {
        int sampleRate = 44100;
        short[] samples = generateNonMusicalShrinkCuePcm(durationSec, sampleRate, 1);
        byte[] pcmData = new byte[samples.length * 2];
        ByteBuffer buf = ByteBuffer.wrap(pcmData).order(ByteOrder.LITTLE_ENDIAN);
        for (short s : samples) {
            buf.putShort(s);
        }

        int byteRate = sampleRate * 2;
        int dataSize = pcmData.length;
        ByteBuffer header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
        header.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        header.putInt(36 + dataSize);
        header.put("WAVE".getBytes(StandardCharsets.US_ASCII));
        header.put("fmt ".getBytes(StandardCharsets.US_ASCII));
        header.putInt(16);
        header.putShort((short) 1);
        header.putShort((short) 1);
        header.putInt(sampleRate);
        header.putInt(byteRate);
        header.putShort((short) 2);
        header.putShort((short) 16);
        header.put("data".getBytes(StandardCharsets.US_ASCII));
        header.putInt(dataSize);

        try (FileOutputStream fos = new FileOutputStream(outFile)) {
            fos.write(header.array());
            fos.write(pcmData);
            fos.flush();
        }
        return outFile;
    }
}
