package jp.oquno.localtranscriber;

import android.net.Uri;
import android.os.ParcelFileDescriptor;
import jp.oquno.localtranscriber.ITranscriptionCallback;
import jp.oquno.localtranscriber.TranscriptionJobInfo;

interface ITranscriptionService {
    /** Returns the AIDL contract version (currently 1). */
    int getApiVersion();

    /**
     * Enqueues an audio file referenced by a content:// Uri without opening UI.
     * Caller retains full ownership of the original audio file.
     * Returns the assigned jobId.
     */
    String enqueueUri(in Uri audioUri, String displayName, String language, boolean paced);

    /**
     * Enqueues an audio stream provided via ParcelFileDescriptor without opening UI.
     * The service stages a private copy for resumable background processing and closes its fd.
     * Returns the assigned jobId.
     */
    String enqueueFileDescriptor(in ParcelFileDescriptor audioFd, String displayName, String language, boolean paced);

    /** Returns current status snapshot for jobId, or null if not found / not owned by caller. */
    TranscriptionJobInfo getJobStatus(String jobId);

    /** Lists jobs owned by the caller, newest first. */
    List<TranscriptionJobInfo> listJobs();

    /** Cancels a queued or running job. Returns true if the job was active/queued and cancelled. */
    boolean cancelJob(String jobId);

    /**
     * Grants temporary read permission to the caller and returns a content:// Uri
     * for the UTF-8 transcript text (available once at least one segment is saved).
     */
    Uri getResultUri(String jobId);

    /**
     * Grants temporary read permission to the caller and returns a content:// Uri
     * for the UTF-8 diagnostics log.
     */
    Uri getDiagnosticsUri(String jobId);

    /** Deletes stored transcript/diagnostics for a finished job. Never touches caller's original audio. */
    boolean deleteJobResult(String jobId);

    void registerCallback(ITranscriptionCallback callback);
    void unregisterCallback(ITranscriptionCallback callback);
}
