package jp.oquno.localtranscriber;

import jp.oquno.localtranscriber.TranscriptionJobInfo;

oneway interface ITranscriptionCallback {
    void onJobUpdated(in TranscriptionJobInfo job);
}
