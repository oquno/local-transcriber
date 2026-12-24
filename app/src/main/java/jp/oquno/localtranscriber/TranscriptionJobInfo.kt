package jp.oquno.localtranscriber

import android.os.Parcel
import android.os.Parcelable

/**
 * Parcelable status snapshot exposed over [ITranscriptionService] and [ITranscriptionCallback].
 */
data class TranscriptionJobInfo(
    val jobId: String,
    val displayName: String,
    val state: Int,
    val progressPercent: Int,
    val decodedBytes: Long,
    val sentBytes: Long,
    val totalEstimatedBytes: Long,
    val segmentCount: Int,
    val confirmedChars: Int,
    val eofSent: Boolean,
    val createdAtMs: Long,
    val startedAtMs: Long,
    val updatedAtMs: Long,
    val finishedAtMs: Long,
    val resultUri: String?,
    val diagnosticsUri: String?,
    val statusMessage: String,
    val errorMessage: String?,
    val language: String,
    val paced: Boolean
) : Parcelable {

    val isTerminal: Boolean
        get() = state == STATE_SUCCEEDED ||
            state == STATE_FAILED ||
            state == STATE_CANCELLED ||
            state == STATE_INCOMPLETE

    fun stateLabel(): String = stateName(state)

    override fun describeContents(): Int = 0

    override fun writeToParcel(dest: Parcel, flags: Int) {
        dest.writeString(jobId)
        dest.writeString(displayName)
        dest.writeInt(state)
        dest.writeInt(progressPercent)
        dest.writeLong(decodedBytes)
        dest.writeLong(sentBytes)
        dest.writeLong(totalEstimatedBytes)
        dest.writeInt(segmentCount)
        dest.writeInt(confirmedChars)
        dest.writeInt(if (eofSent) 1 else 0)
        dest.writeLong(createdAtMs)
        dest.writeLong(startedAtMs)
        dest.writeLong(updatedAtMs)
        dest.writeLong(finishedAtMs)
        dest.writeString(resultUri)
        dest.writeString(diagnosticsUri)
        dest.writeString(statusMessage)
        dest.writeString(errorMessage)
        dest.writeString(language)
        dest.writeInt(if (paced) 1 else 0)
    }

    companion object {
        const val API_VERSION = 1

        const val STATE_QUEUED = 0
        const val STATE_RUNNING = 1
        const val STATE_SUCCEEDED = 2
        const val STATE_FAILED = 3
        const val STATE_CANCELLED = 4
        const val STATE_INCOMPLETE = 5

        fun stateName(state: Int): String = when (state) {
            STATE_QUEUED -> "待機中"
            STATE_RUNNING -> "処理中"
            STATE_SUCCEEDED -> "完了"
            STATE_FAILED -> "失敗"
            STATE_CANCELLED -> "中断"
            STATE_INCOMPLETE -> "要確認(途中結果あり)"
            else -> "不明($state)"
        }

        @JvmField
        val CREATOR: Parcelable.Creator<TranscriptionJobInfo> =
            object : Parcelable.Creator<TranscriptionJobInfo> {
                override fun createFromParcel(source: Parcel): TranscriptionJobInfo =
                    TranscriptionJobInfo(
                        jobId = source.readString().orEmpty(),
                        displayName = source.readString().orEmpty(),
                        state = source.readInt(),
                        progressPercent = source.readInt(),
                        decodedBytes = source.readLong(),
                        sentBytes = source.readLong(),
                        totalEstimatedBytes = source.readLong(),
                        segmentCount = source.readInt(),
                        confirmedChars = source.readInt(),
                        eofSent = source.readInt() != 0,
                        createdAtMs = source.readLong(),
                        startedAtMs = source.readLong(),
                        updatedAtMs = source.readLong(),
                        finishedAtMs = source.readLong(),
                        resultUri = source.readString(),
                        diagnosticsUri = source.readString(),
                        statusMessage = source.readString().orEmpty(),
                        errorMessage = source.readString(),
                        language = source.readString().orEmpty(),
                        paced = source.readInt() != 0
                    )

                override fun newArray(size: Int): Array<TranscriptionJobInfo?> = arrayOfNulls(size)
            }
    }
}
