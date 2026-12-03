package com.whispertflite.utils;

import static java.lang.Math.cos;
import static java.lang.Math.log10;
import static java.lang.Math.sin;

import android.util.Log;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class WhisperUtil {
    private static final String TAG = "WhisperUtil";

    public static final int WHISPER_SAMPLE_RATE = 16000;
    public static final int WHISPER_N_FFT = 400;
    public static final int WHISPER_N_MEL = 80;
    public static final int WHISPER_HOP_LENGTH = 160;
    public static final int WHISPER_CHUNK_SIZE = 30;

    // cos/sin of 2*PI*i/WHISPER_N_FFT. fft() only splits WHISPER_N_FFT into divisors of it, so
    // every angle it needs is a multiple of 2*PI/WHISPER_N_FFT and can be looked up here.
    private static final float[] COS_TABLE = new float[WHISPER_N_FFT];
    private static final float[] SIN_TABLE = new float[WHISPER_N_FFT];

    static {
        for (int i = 0; i < WHISPER_N_FFT; i++) {
            double angle = 2 * Math.PI * i / WHISPER_N_FFT;
            COS_TABLE[i] = (float) cos(angle);
            SIN_TABLE[i] = (float) sin(angle);
        }
    }

    private final WhisperVocab vocab = new WhisperVocab();
    private final WhisperFilter filters = new WhisperFilter();
    private final WhisperMel mel = new WhisperMel();

    // Helper functions definitions
    public int getTokenTranslate() {
        return vocab.tokenTRANSLATE;
    }

    public int getTokenTranscribe() {
        return vocab.tokenTRANSCRIBE;
    }

    public int getTokenEOT() {
        return vocab.tokenEOT;
    }

    public int getTokenSOT() {
        return vocab.tokenSOT;
    }

    public int getTokenPREV() {
        return vocab.tokenPREV;
    }

    public int getTokenSOLM() {
        return vocab.tokenSOLM;
    }

    public int getTokenNOT() {
        return vocab.tokenNOT;
    }

    public int getTokenBEG() {
        return vocab.tokenBEG;
    }

    public byte[] getWordFromToken(int token) {
        return vocab.tokenToWord.get(token);
    }

    // Load filters and vocab data from pre-generated filters_vocab_en.bin file
    public boolean loadFiltersAndVocab(boolean multilingual, String vocabPath) throws IOException {

        // Read vocab file
        byte[] bytes = Files.readAllBytes(Paths.get(vocabPath));
        ByteBuffer vocabBuf = ByteBuffer.wrap(bytes);
        vocabBuf.order(ByteOrder.nativeOrder());
        Log.d(TAG, "Vocab file size: " + vocabBuf.limit());

        // @magic:USEN
        int magic = vocabBuf.getInt();
        if (magic == 0x5553454e) {
            Log.d(TAG, "Magic number: " + magic);
        } else {
            Log.d(TAG, "Invalid vocab file (bad magic: " + magic + "), " + vocabPath);
            return false;
        }

        // Load mel filters
        filters.nMel = vocabBuf.getInt();
        filters.nFft = vocabBuf.getInt();
        Log.d(TAG, "n_mel:" + filters.nMel + ", n_fft:" + filters.nFft);

        byte[] filterData = new byte[filters.nMel * filters.nFft * Float.BYTES];
        vocabBuf.get(filterData, 0, filterData.length);
        ByteBuffer filterBuf = ByteBuffer.wrap(filterData);
        filterBuf.order(ByteOrder.nativeOrder());

        filters.data = new float[filters.nMel * filters.nFft];
        for (int i = 0; filterBuf.hasRemaining(); i++) {
            filters.data[i] = filterBuf.getFloat();
        }

        // Load vocabulary
        int nVocab = vocabBuf.getInt();
        Log.d(TAG, "nVocab: " + nVocab);
        for (int i = 0; i < nVocab; i++) {
            int len = vocabBuf.getInt();
            byte[] wordBytes = new byte[len];
            vocabBuf.get(wordBytes, 0, wordBytes.length);
            vocab.tokenToWord.put(i, wordBytes);
        }

        // Add additional vocab ids
        int nVocabAdditional;
        if (!multilingual) {
            nVocabAdditional = vocab.nVocabEnglish;
        } else {
            nVocabAdditional = vocab.nVocabMultilingual;
            vocab.tokenEOT++;
            vocab.tokenSOT++;
            vocab.tokenPREV++;
            vocab.tokenSOLM++;
            vocab.tokenNOT++;
            vocab.tokenBEG++;
        }

        for (int i = nVocab; i < nVocabAdditional; i++) {
            String word;
            if (i > vocab.tokenBEG) {
                word = "[_TT_" + (i - vocab.tokenBEG) + "]";
            } else if (i == vocab.tokenEOT) {
                word = "[_EOT_]";
            } else if (i == vocab.tokenSOT) {
                word = "[_SOT_]";
            } else if (i == vocab.tokenPREV) {
                word = "[_PREV_]";
            } else if (i == vocab.tokenNOT) {
                word = "[_NOT_]";
            } else if (i == vocab.tokenBEG) {
                word = "[_BEG_]";
            } else {
                word = "[_extra_token_" + i + "]";
            }

            vocab.tokenToWord.put(i, word.getBytes(StandardCharsets.UTF_8));
            //Log.d(TAG, "i= " + i + ", word= " + word);
        }

        return true;
    }

    // nSamples size => WHISPER_SAMPLE_RATE * WHISPER_CHUNK_SIZE => 480000
    // meaningfulSamples is the part which contains recorded data
    public float[] getMelSpectrogram(float[] samples, int nSamples, int meaningfulSamples, int nThreads) {

        int fftSize = WHISPER_N_FFT;
        int fftStep = WHISPER_HOP_LENGTH;

        mel.nMel = WHISPER_N_MEL;
        mel.nLen = nSamples / fftStep;
        mel.data = new float[mel.nMel * mel.nLen];

        // Calculate the number of meaningful frames
        int meaningfulFrames = meaningfulSamples / fftStep;

        float[] hann = new float[fftSize];
        for (int i = 0; i < fftSize; i++) {
            hann[i] = (float) (0.5 * (1.0 - cos(2.0 * Math.PI * i / fftSize)));
        }

        int nFft = 1 + fftSize / 2;

        // Calculate mel values using multiple threads
        List<Thread> workers = new ArrayList<>();
        for (int iw = 0; iw < nThreads; iw++) {
            final int ith = iw;  // Capture iw in a final variable for use in the lambda
            Thread thread = new Thread(() -> {
                // Inside the thread, ith will have the same value as iw (first value is 0)
                Log.d(TAG, "Thread " + ith + " started.");

                float[] fftIn = new float[fftSize];
                Arrays.fill(fftIn, 0.0f);
                float[] fftOut = new float[fftSize * 2];

                for (int i = ith; i < meaningfulFrames; i += nThreads) { // Limit to meaningful frames

                    int offset = i * fftStep;

                    // apply Hanning window
                    for (int j = 0; j < fftSize; j++) {
                        if (offset + j < meaningfulSamples) { // Limit to meaningful samples
                            fftIn[j] = hann[j] * samples[offset + j];
                        } else {
                            fftIn[j] = 0.0f;
                        }
                    }

                    // FFT -> mag^2
                    fft(fftIn, fftOut);
                    for (int j = 0; j < fftSize; j++) {
                        fftOut[j] = fftOut[2 * j] * fftOut[2 * j] + fftOut[2 * j + 1] * fftOut[2 * j + 1];
                    }

                    for (int j = 1; j < fftSize / 2; j++) {
                        fftOut[j] += fftOut[fftSize - j];
                    }

                    // mel spectrogram
                    for (int j = 0; j < mel.nMel; j++) {
                        double sum = 0.0;
                        for (int k = 0; k < nFft; k++) {
                            sum += (fftOut[k] * filters.data[j * nFft + k]);
                        }

                        if (sum < 1e-10) {
                            sum = 1e-10;
                        }

                        sum = log10(sum);
                        mel.data[j * mel.nLen + i] = (float) sum;
                    }
                }

                // Pad the remaining frames with a default value (e.g., -8.0)
                for (int i = ith + meaningfulFrames; i < mel.nLen; i += nThreads) {
                    for (int j = 0; j < mel.nMel; j++) {
                        mel.data[j * mel.nLen + i] = -8.0f; // Default padding value
                    }
                }

            });
            workers.add(thread);
            thread.start();
        }

        // Wait for all threads to finish
        for (Thread worker : workers) {
            try {
                worker.join();
            } catch (InterruptedException e) {
                e.printStackTrace();
            }
        }

        // clamping and normalization
        double mmax = -1e20;
        for (int i = 0; i < mel.nMel * mel.nLen; i++) {
            if (mel.data[i] > mmax) {
                mmax = mel.data[i];
            }
        }

        mmax -= 8.0;
        for (int i = 0; i < mel.nMel * mel.nLen; i++) {
            if (mel.data[i] < mmax) {
                mel.data[i] = (float) mmax;
            }
            mel.data[i] = (float) ((mel.data[i] + 4.0) / 4.0);
        }

        return mel.data;
    }

    // input.length must divide WHISPER_N_FFT, see COS_TABLE
    private void dft(float[] input, float[] output) {
        int inSize = input.length;
        int step = WHISPER_N_FFT / inSize;
        for (int k = 0; k < inSize; k++) {
            float re = 0.0f;
            float im = 0.0f;
            for (int n = 0; n < inSize; n++) {
                int index = (k * n % inSize) * step; // angle 2*PI*k*n/inSize, reduced to [0, 2*PI)
                re += input[n] * COS_TABLE[index];
                im -= input[n] * SIN_TABLE[index];
            }
            output[k * 2 + 0] = re;
            output[k * 2 + 1] = im;
        }
    }

    // input.length must divide WHISPER_N_FFT, see COS_TABLE
    private void fft(float[] input, float[] output) {
        int inSize = input.length;
        if (inSize == 1) {
            output[0] = input[0];
            output[1] = 0.0f;
            return;
        }

        if (inSize % 2 == 1) {
            dft(input, output);
            return;
        }

        float[] even = new float[inSize / 2];
        float[] odd = new float[inSize / 2];

        int indxEven = 0;
        int indxOdd = 0;
        for (int i = 0; i < inSize; i++) {
            if (i % 2 == 0) {
                even[indxEven] = input[i];
                indxEven++;
            } else {
                odd[indxOdd] = input[i];
                indxOdd++;
            }
        }

        float[] evenFft = new float[inSize];
        float[] oddFft = new float[inSize];

        fft(even, evenFft);
        fft(odd, oddFft);
        int step = WHISPER_N_FFT / inSize;
        for (int k = 0; k < inSize / 2; k++) {
            float re = COS_TABLE[k * step];  // angle 2*PI*k/inSize
            float im = -SIN_TABLE[k * step];
            float reOdd = oddFft[2 * k + 0];
            float imOdd = oddFft[2 * k + 1];
            output[2 * k + 0] = evenFft[2 * k + 0] + re * reOdd - im * imOdd;
            output[2 * k + 1] = evenFft[2 * k + 1] + re * imOdd + im * reOdd;
            output[2 * (k + inSize / 2) + 0] = evenFft[2 * k + 0] - re * reOdd + im * imOdd;
            output[2 * (k + inSize / 2) + 1] = evenFft[2 * k + 1] - re * imOdd - im * reOdd;
        }
    }

    // Helper class definitions
    private static class WhisperVocab {

        // Token types
        int tokenEOT = 50256; // end of transcript
        int tokenSOT = 50257; // start of transcript
        int tokenPREV = 50360;
        int tokenSOLM = 50361; // ??
        int tokenNOT = 50362; // no timestamps
        int tokenBEG = 50363;

        // Available tasks
        final int tokenTRANSLATE = 50358;
        final int tokenTRANSCRIBE = 50359;

        // Vocab types
        final int nVocabEnglish = 51864;       // for english only vocab
        final int nVocabMultilingual = 51865;  // for multilingual vocab
        Map<Integer, byte[]> tokenToWord = new HashMap<Integer, byte[]>();
    }

    private static class WhisperFilter {
        int nMel = 0;
        int nFft = 0;
        float[] data;
    }

    private static class WhisperMel {
        int nLen = 0;
        int nMel = 0;
        float[] data;
    }

}
