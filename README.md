# Local Transcriber 0.1.0

Pixel 7で Android 標準のオンデバイス音声認識が外部音声ファイルに使えるかを確認し、外部アプリからも汎用文字起こし基盤として呼び出せるようにするためのアプリです。reSpeaker Clip固有の処理、Whisper、独自モデル、クラウドAPIは含みません。

## 機能

- Android 13 (API 33) 以降、Kotlin、Android SDK のみ（AndroidX・外部ライブラリなし）。ネットワーク権限なし。
- ファイル選択 / 他アプリからの音声ファイル共有（`ACTION_SEND`）。
- 外部アプリからの自動文字起こし連携（AIDL バインドサービス `TranscriptionService` + 永続ジョブキュー + Foreground Service + 読み取り専用 `TranscriptContentProvider`）。画面を開かずに音声ファイルを投入し、進捗監視・中断・結果URI取得が可能。
- Android `MediaExtractor` と `MediaCodec` で最初の音声トラックを読み込み、PCM16 little-endian、16 kHz、モノラルへ変換。WAV、MP3、M4A/AAC、Ogg/Opus、FLACなど、端末のデコーダが対応する形式。独自コンテナは未対応。
- `createOnDeviceSpeechRecognizer()` でのみ認識する。通常のクラウド用 `SpeechRecognizer` へのフォールバックはしない。
- `EXTRA_AUDIO_SOURCE` に `ParcelFileDescriptor` の読み取り側、`EXTRA_SEGMENTED_SESSION` に `EXTRA_AUDIO_SOURCE` を指定。書き込み側を閉じてEOFを通知。
- `onSegmentResults` の確定結果を改行区切りで格納し、確定セグメントごとにアプリ専用ストレージへ逐次自動保存（中断・エラー・強制終了後も「保存済みの結果を回収」から復元可能）。`onPartialResults` は参考表示のみ。通常の `onResults` のみ返った場合は要確認として結果を保存できる。
- UTF-8 TXT出力、診断ログの保存（高頻度の開始/終了・暫定・イベントを集約して軽量化）、PCM変換進捗（進捗率・経過時間・推定残り時間）、PCM転送率と音声認識進捗の分離表示、処理速度、エラーコード、セグメント数。
- 最速送信 / 実時間相当の送信を切り替え可能。初期30秒送信停止、送信中60秒無活動、EOF後は最後の認識進捗イベントから60秒無活動（および音声長に応じた最大待機上限）でタイムアウト。
- `MediaExtractor` / `MediaCodec` によるデコード・リサンプリングと PCM パイプ送信を有界リングバッファ（2 MiB・バックプレッシャー付き）で並行ストリーミング処理し、一時PCMファイルを作成しない（旧バージョンが残した一時ファイルは起動時に掃除）。元音声は削除しない。
- Android 13+ 対応 Adaptive Icon（通常・丸・モノクロームテーマアイコン）および通知用モノクロアイコンを同梱。

## 外部アプリからの自動連携（AIDL）

reSpeaker Clip 連携などの呼び出し元アプリから、画面を開かずに音声ファイルを渡して結果テキスト URI を取得できます。原音の保持・削除の判断はすべて呼び出し元に委ねます（本アプリは原音を変更・削除しません）。

### 接続仕様

- **Service Action**: `jp.oquno.localtranscriber.action.TRANSCRIBE_SERVICE`
- **Package**: `jp.oquno.localtranscriber`
- **AIDL 契約**:
  - `app/src/main/aidl/jp/oquno/localtranscriber/ITranscriptionService.aidl`
  - `app/src/main/aidl/jp/oquno/localtranscriber/ITranscriptionCallback.aidl`
  - `app/src/main/aidl/jp/oquno/localtranscriber/TranscriptionJobInfo.aidl`
- **結果取得 ContentProvider**: `jp.oquno.localtranscriber.provider`（`exported="false"`, `grantUriPermissions="true"`。`getResultUri()` / `getDiagnosticsUri()` 呼び出し時に呼び出し元パッケージへ読み取り権限を付与して返却）

### 主なメソッド（API version 1）

| メソッド | 説明 |
| --- | --- |
| `getApiVersion()` | 契約バージョン（`1`）を返す |
| `enqueueUri(audioUri, displayName, language, paced)` | `content://` URI をキューに追加して `jobId` を返す。永続権限がない場合はアプリ内へ一時ステージングコピーし、終了/中断時に自動削除（原音は触らない） |
| `enqueueFileDescriptor(audioFd, displayName, language, paced)` | `ParcelFileDescriptor` からステージングしてキューに追加（URI権限不要） |
| `getJobStatus(jobId)` / `listJobs()` | 呼び出し元 UID が所有するジョブの状態・進捗・セグメント数・結果URIを取得 |
| `cancelJob(jobId)` | 待機中または実行中のジョブを中断 |
| `getResultUri(jobId)` / `getDiagnosticsUri(jobId)` | UTF-8 結果テキスト / 診断ログの `content://` URI を読み取り権限付きで取得 |
| `deleteJobResult(jobId)` | 完了済みジョブの保存結果・診断ログを本アプリ側から削除（原音は触らない） |
| `registerCallback(cb)` / `unregisterCallback(cb)` | 進捗・状態変化を `oneway` コールバックで受信 |

### バックグラウンド処理と再開性

- ジョブは `filesDir/jobs/<jobId>/meta.properties` にアトミック保存され、FIFO 順に Foreground Service（`foregroundServiceType="dataSync"`）で処理されます。
- プロセス強制終了などで `STATE_RUNNING` のまま中断されたジョブは、次回サービス起動時（`START_STICKY` による再起動や再バインド時）に自動検出され、最大3回まで再キューイングされます。
- 再開上限超過や途中失敗時でも、確定済みセグメントが残っていれば `STATE_INCOMPLETE` として `getResultUri(jobId)` から途中結果を回収できます。
- 事前条件として、端末上で `Local Transcriber` を一度開いて `RECORD_AUDIO` 権限を許可しておく必要があります（未許可のままジョブ実行すると `STATE_FAILED` で案内メッセージを返します）。

### 呼び出し元の最小サンプル（Kotlin）

```kotlin
val intent = Intent("jp.oquno.localtranscriber.action.TRANSCRIBE_SERVICE")
    .setPackage("jp.oquno.localtranscriber")
context.bindService(intent, object : ServiceConnection {
    override fun onServiceConnected(name: ComponentName, binder: IBinder) {
        val svc = ITranscriptionService.Stub.asInterface(binder)
        // 1) FileProvider の URI を使う場合は事前に read 権限を付与
        context.grantUriPermission(
            "jp.oquno.localtranscriber", audioUri, Intent.FLAG_GRANT_READ_URI_PERMISSION
        )
        val jobId = svc.enqueueUri(audioUri, "clip_001.m4a", "ja-JP", false)
        // または ParcelFileDescriptor を直接渡す:
        // val jobId = svc.enqueueFileDescriptor(pfd, "clip_001.m4a", "ja-JP", false)
    }
    override fun onServiceDisconnected(name: ComponentName) {}
}, Context.BIND_AUTO_CREATE)
```

## ビルド

Android Studio でこのディレクトリを開き、Gradle Sync後に実行してください。
JDK 17、Android SDK Platform 35、Android Build Tools 35.0.0、Gradle 8.9、AGP 8.7.3、Kotlin 2.0.21。

```bash
./gradlew testDebugUnitTest assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

### 代替スタンドアロンビルド

Gradle プラグイン取得ができない環境でも、SDK Platform 35 / Build Tools 35.0.0 / 展開済み Gradle 8.9 / JDK 17 があれば `build-standalone.sh` でリソース・AIDL 込みのデバッグ署名 APK を生成できます。

```bash
export ANDROID_HOME=/path/to/android-sdk
export GRADLE_HOME=/path/to/gradle-8.9
./build-standalone.sh
adb install -r build/standalone/LocalTranscriber-debug.apk
```

## Pixel 7での検証手順

1. 端末の音声認識の言語モデル（日本語）を事前に利用可能にする。「オンデバイス・日本語の対応状態を確認」ボタンで `installedOnDeviceLanguages` 等を確認。
2. 自分の声で、例えば「紫の箱に入った三本の鉛筆」「最後の確認用の文は京都の時計です」のような特徴的な文を録音しておく。前後に無音をいれるとよい。
3. 機内モードにして Wi-Fi もオフにする。
4. アプリを開き、録音を指定して開始。`RECORD_AUDIO` 許可を求められた場合は許可する（`SpeechRecognizer` の要求）。実行時にはマイクに話しかけず、できるだけ静かな場所で試す。
5. 結果が録音内容に一致するか、最後の文まで認識されるかを確認。最速送信で失敗したら低速互換モードでも試す。
6. 診断ログをTXT保存。短い音声（10〜30秒）→ 5分 → 30分 → 1時間以上と段階的に検証。
7. 空の音声・長い無音・未対応ファイル・認識中の中断・アプリ強制終了後の結果回収も検証する。

### Tensor G2 TPU 使用状況・消費電力・発熱の確認方法

標準の `SpeechRecognizer` API からは Tensor G2 TPU（EdgeTPU / `gs201`）を直接指定・取得できませんが、Pixel 7 実機と `adb` を使って以下の観点から確認・計測できます。

1. **Perfetto で EdgeTPU / NNAPI / 電力レールをトレース**（設定テンプレート: `docs/pixel7-tpu-trace.pbtx`）
   ```bash
   adb push docs/pixel7-tpu-trace.pbtx /data/local/tmp/
   adb shell perfetto -c /data/local/tmp/pixel7-tpu-trace.pbtx \
     -o /data/local/tmp/tpu_speech_trace.perfetto-trace
   # トレース中に Local Transcriber で文字起こしを実行
   adb pull /data/local/tmp/tpu_speech_trace.perfetto-trace .
   ```
   取得したファイルを [ui.perfetto.dev](https://ui.perfetto.dev/) で開き、`edgetpu/*` カーネルイベント、`nnapi` スライス、および `android.power`（ODPM 電力レール）のアクティビティを確認します。
2. **PowerStats / 電力・発熱スナップショット（処理前後で比較）**
   ```bash
   adb shell dumpsys powerstats | grep -iE "rail|channel|edgetpu|tpu|energy"
   adb shell dumpsys battery
   adb shell dumpsys thermalservice
   ```
   ※ Android 14/15 以降では一般シェルから見える電力レールが制限・集約される場合があります。
3. **CPU 使用率と EdgeTPU ドライバ / ログの補助確認**
   ```bash
   adb shell ls -l /dev/edgetpu*
   adb shell dumpsys cpuinfo | grep -iE "google|speech|localtranscriber"
   adb logcat -d | grep -iE "edgetpu|darwinn|soda|speech"
   ```
   長時間音声を高速（実時間超）で処理しているにもかかわらず `com.google.android.as` / Google 音声サービスの CPU 負荷が相対的に低い場合、TPU オフロードが効いている強い傍証になります。

### 判定の考え方

- 機内モードで録音固有の文が一致し、全PCM送信、EOF、`onSegmentResults`、`onEndOfSegmentedSession` が確認できれば、標準APIでオフラインの外部ファイル認識が成立した強い証拠になる。
- PCMをパイプに書けたという事実だけでは、サービスが全PCMを認識した証拠にならない。文字起こし内容と末尾の照合が必須。
- `onResults` のみで終了、途中終了、送信停止、言語モデル未導入等は診断ログから切り分ける。
- `EXTRA_AUDIO_SOURCE` は認識サービスによって無視され、マイクへ戻る可能性がある。アプリからマイク使用を完全に排除できるとは限らない。権限を要するのは標準APIの仕様。
- `INTERNET` 権限を持たないアプリでも、OSの音声認識サービスには別の権限がある。従ってオフライン動作は機内モードで実証する。

## 現在の制限

- 単一セッションで長時間入力できるかを検証するため、音声を意図的に分割する処理・VADは未実装。
- デコーダ対応外の形式、PCMの不正なフレーム、端末側の認識セッション時間制限はエラーになる場合がある。
- 単純な平均化によるリサンプリング。検証用で高品質なフィルタではない。
- タイムスタンプ、話者分離、出力の自動アップロード、元音声の自動削除は対象外。
- 端末側のモデルが未導入ならオフライン認識は成立しない。このアプリ自身はモデルを配布・取得しない。

## 公式仕様

- https://developer.android.com/reference/android/speech/SpeechRecognizer
- https://developer.android.com/reference/android/speech/RecognizerIntent#EXTRA_AUDIO_SOURCE
- https://developer.android.com/reference/android/speech/RecognizerIntent#EXTRA_SEGMENTED_SESSION
- https://developer.android.com/reference/android/speech/RecognitionListener
