package com.whispertflite.asr;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;
import android.util.Log;

import androidx.core.app.ActivityCompat;

import com.konovalov.vad.webrtc.Vad;
import com.konovalov.vad.webrtc.VadWebRTC;
import com.konovalov.vad.webrtc.config.FrameSize;
import com.konovalov.vad.webrtc.config.Mode;
import com.konovalov.vad.webrtc.config.SampleRate;
import com.whispertflite.R;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

public class Recorder {

    public interface RecorderListener {
        void onUpdateReceived(String message);
    }

    private static final String TAG = "Recorder";
    public static final String ACTION_STOP = "Stop";
    public static final String ACTION_RECORD = "Record";
    public static final String MSG_RECORDING = "Recording...";
    public static final String MSG_RECORDING_DONE = "Recording done...!";
    public static final String MSG_RECORDING_ERROR = "Recording error...";
    public static final int SAMPLE_RATE_HZ = 16000;
    private static final int POLL_TIMEOUT_MS = 100;
    private static final long DRAIN_TIMEOUT_MS = 60_000;

    private final Context mContext;
    private final AtomicBoolean mInProgress = new AtomicBoolean(false);

    private RecorderListener mListener;
    private final Lock lock = new ReentrantLock();
    private final Condition hasTask = lock.newCondition();
    // Used by stop() to wait until recordAudio() finishes and notifies here
    private final Object fileSavedLock = new Object();

    private volatile boolean shouldStartRecording = false;
    private boolean useVAD = false;
    private VadWebRTC vad = null;
    private static final int VAD_FRAME_SIZE = 480;

    private volatile ParcelFileDescriptor externalSource = null;

    private final Thread workerThread;

    public Recorder(Context context) {
        this.mContext = context;

        // Initialize and start the worker thread
        workerThread = new Thread(this::recordLoop);
        workerThread.start();
    }

    public void setListener(RecorderListener listener) {
        this.mListener = listener;
    }

    /**
     * Read the next recording from the given source instead of the microphone, e.g. a pipe passed
     * via RecognizerIntent.EXTRA_AUDIO_SOURCE. The audio must be 16 kHz mono PCM 16 bit.
     * Must be called before {@link #start()}. The recorder takes ownership and closes the source
     * when the recording ends.
     */
    public void setAudioSource(ParcelFileDescriptor source) {
        this.externalSource = source;
    }


    public void start() {
        if (!mInProgress.compareAndSet(false, true)) {
            Log.d(TAG, "Recording is already in progress...");
            return;
        }
        lock.lock();
        try {
            Log.d(TAG, "Recording starts now");
            shouldStartRecording = true;
            hasTask.signal();
        } finally {
            lock.unlock();
        }
    }

    public void initVad(){
        vad = Vad.builder()
                .setSampleRate(SampleRate.SAMPLE_RATE_16K)
                .setFrameSize(FrameSize.FRAME_SIZE_480)
                .setMode(Mode.VERY_AGGRESSIVE)
                .setSilenceDurationMs(800)
                .setSpeechDurationMs(200)
                .build();
        useVAD = true;
        Log.d(TAG, "VAD initialized");
    }


    public void stop() {
        Log.d(TAG, "Recording stopped");
        mInProgress.set(false);

        // Wait for the recording thread to finish
        synchronized (fileSavedLock) {
            try {
                fileSavedLock.wait(); // Wait until notified by the recording thread
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt(); // Restore interrupted status
            }
        }
    }

    public boolean isInProgress() {
        return mInProgress.get();
    }

    private void sendUpdate(String message) {
        if (mListener != null)
            mListener.onUpdateReceived(message);
    }


    private void recordLoop() {
        while (true) {
            lock.lock();
            try {
                while (!shouldStartRecording) {
                    hasTask.await();
                }
                shouldStartRecording = false;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } finally {
                lock.unlock();
            }

            // Start recording process
            ParcelFileDescriptor source = externalSource;
            externalSource = null;
            try {
                recordAudio(source);
            } catch (Exception e) {
                Log.e(TAG, "Recording error...", e);
                sendUpdate(e.getMessage());
            } finally {
                mInProgress.set(false);
                if (source != null) {
                    drainSource(source);
                    closeQuietly(source);
                }
            }
        }
    }

    /**
     * Records from the microphone, or from {@code source} if it is not null.
     */
    private void recordAudio(ParcelFileDescriptor source) {
        boolean useMicrophone = source == null;
        if (useMicrophone && ActivityCompat.checkSelfPermission(mContext, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Log.d(TAG, "AudioRecord permission is not granted");
            sendUpdate(mContext.getString(R.string.need_record_audio_permission));
            return;
        }

        int channels = 1;
        int bytesPerSample = 2;
        int sampleRateInHz = SAMPLE_RATE_HZ;
        int channelConfig = AudioFormat.CHANNEL_IN_MONO;
        int audioFormat = AudioFormat.ENCODING_PCM_16BIT;
        int audioSource = MediaRecorder.AudioSource.VOICE_RECOGNITION;

        int bufferSize = AudioRecord.getMinBufferSize(sampleRateInHz, channelConfig, audioFormat);
        if (bufferSize < VAD_FRAME_SIZE * 2) bufferSize = VAD_FRAME_SIZE * 2;

        AudioManager audioManager = null;
        AudioRecord audioRecord = null;
        if (useMicrophone) {
            audioManager = (AudioManager) mContext.getSystemService(Context.AUDIO_SERVICE);
            audioManager.startBluetoothSco();
            audioManager.setBluetoothScoOn(true);

            AudioRecord.Builder builder = new AudioRecord.Builder()
                    .setAudioSource(audioSource)
                    .setAudioFormat(new AudioFormat.Builder()
                            .setChannelMask(channelConfig)
                            .setEncoding(audioFormat)
                            .setSampleRate(sampleRateInHz)
                            .build())
                    .setBufferSizeInBytes(bufferSize);

            audioRecord = builder.build();
            audioRecord.startRecording();
        } else {
            Log.d(TAG, "Reading audio from external source");
        }

        // Calculate maximum byte counts for 30 seconds (for saving)
        int bytesForThirtySeconds = sampleRateInHz * bytesPerSample * channels * 30;

        ByteArrayOutputStream outputBuffer = new ByteArrayOutputStream(); // Output buffer; truncated to 30s before passing to RecordBuffer

        byte[] audioData = new byte[bufferSize];
        int totalBytesRead = 0;

        boolean isSpeech;
        boolean isRecording = false;
        byte[] vadAudioBuffer = new byte[VAD_FRAME_SIZE * 2];  // One frame at 16-bit (480 samples × 2 bytes)

        while (mInProgress.get() && totalBytesRead < bytesForThirtySeconds) { // Save all bytes read up to 30 seconds
            int bytesRead = useMicrophone
                    ? audioRecord.read(audioData, 0, VAD_FRAME_SIZE * 2)
                    : readFromSource(source, audioData, VAD_FRAME_SIZE * 2);
            if (bytesRead > 0) {
                outputBuffer.write(audioData, 0, bytesRead);
                totalBytesRead += bytesRead;
            } else {
                Log.d(TAG, "Audio input ended, bytes read: " + bytesRead);
                break;
            }

            if (useVAD){
                byte[] outputBufferByteArray = outputBuffer.toByteArray();
                if (outputBufferByteArray.length >= VAD_FRAME_SIZE * 2) {
                    // Always use the last VAD_FRAME_SIZE * 2 bytes (16 bit) from outputBuffer for VAD
                    System.arraycopy(outputBufferByteArray, outputBufferByteArray.length - VAD_FRAME_SIZE * 2, vadAudioBuffer, 0, VAD_FRAME_SIZE * 2);

                    isSpeech = vad.isSpeech(vadAudioBuffer);
                    if (isSpeech) {
                        if (!isRecording) {
                            Log.d(TAG, "VAD Speech detected: recording starts");
                            sendUpdate(MSG_RECORDING);
                        }
                        isRecording = true;
                    } else {
                        if (isRecording) {
                            isRecording = false;
                            mInProgress.set(false);
                        }
                    }
                }
            } else {
                if (!isRecording) sendUpdate(MSG_RECORDING);
                isRecording = true;
            }
        }
        Log.d(TAG, "Total bytes recorded: " + totalBytesRead);

        if (useVAD){
            useVAD = false;
            vad.close();
            vad = null;
            Log.d(TAG, "Closing VAD");
        }
        if (useMicrophone) {
            audioRecord.stop();
            audioRecord.release();
            audioManager.stopBluetoothSco();
            audioManager.setBluetoothScoOn(false);
        }

        // Save recorded audio data to BufferStore (up to 30 seconds)
        byte[] data = outputBuffer.toByteArray();
        RecordBuffer.setOutputBuffer(
                Arrays.copyOf(data, Math.min(data.length, bytesForThirtySeconds))
        );

        if (totalBytesRead > 6400){  //min 0.2s
            sendUpdate(MSG_RECORDING_DONE);
        } else {
            sendUpdate(MSG_RECORDING_ERROR);
        }

        // Notify the waiting thread that recording is complete
        synchronized (fileSavedLock) {
            fileSavedLock.notify(); // Notify that recording is finished
        }

    }

    /**
     * Reads {@code length} bytes from {@code source}, like AudioRecord.read() does for the
     * microphone, so that VAD sees the same frame timing for both inputs. Polls with a timeout
     * so that {@link #stop()} is honoured even if the caller stops writing without closing the
     * stream.
     *
     * @return the number of bytes read (less than {@code length} only at end of stream, on error
     * or stop), or -1 if nothing was read
     */
    private int readFromSource(ParcelFileDescriptor source, byte[] buffer, int length) {
        StructPollfd pollFd = new StructPollfd();
        pollFd.fd = source.getFileDescriptor();
        pollFd.events = (short) OsConstants.POLLIN;
        StructPollfd[] pollFds = {pollFd};
        int total = 0;
        try {
            while (total < length && mInProgress.get()) {
                if (Os.poll(pollFds, POLL_TIMEOUT_MS) > 0) {
                    int bytesRead = Os.read(pollFd.fd, buffer, total, length - total);
                    if (bytesRead <= 0) break; // 0: the caller closed the stream
                    total += bytesRead;
                }
            }
        } catch (ErrnoException | InterruptedIOException e) {
            Log.w(TAG, "Reading external audio source failed", e);
        }
        return total > 0 ? total : -1;
    }

    /**
     * Discards what the caller still writes after the recording ended, until it closes the
     * stream or {@link #DRAIN_TIMEOUT_MS} passes. Closing our end alone does not unblock the
     * caller, because the system keeps its own copy of the descriptor, so without draining the
     * caller's writes would block once the pipe buffer is full.
     */
    private static void drainSource(ParcelFileDescriptor source) {
        StructPollfd pollFd = new StructPollfd();
        pollFd.fd = source.getFileDescriptor();
        pollFd.events = (short) OsConstants.POLLIN;
        StructPollfd[] pollFds = {pollFd};
        byte[] buffer = new byte[4096];
        long deadline = System.currentTimeMillis() + DRAIN_TIMEOUT_MS;
        try {
            while (System.currentTimeMillis() < deadline) {
                if (Os.poll(pollFds, POLL_TIMEOUT_MS) > 0
                        && Os.read(pollFd.fd, buffer, 0, buffer.length) <= 0) {
                    return; // the caller closed the stream
                }
            }
            Log.d(TAG, "Stopped draining external audio source after timeout");
        } catch (ErrnoException | InterruptedIOException e) {
            Log.w(TAG, "Draining external audio source failed", e);
        }
    }

    private static void closeQuietly(ParcelFileDescriptor source) {
        if (source == null) return;
        try {
            source.close();
        } catch (IOException e) {
            Log.w(TAG, "Closing external audio source failed", e);
        }
    }

}
