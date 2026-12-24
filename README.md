# Local Transcriber 0.1.0

Pixel 7で Android 標準のオンデバイス音声認識が外部音声ファイルに使えるかを確認するための検証用アプリです。reSpeaker Clip固有の処理、Whisper、独自モデル、クラウドAPIは含みません。

## 機能

- Android 13 (API 33) 以降、Kotlin、Android SDK のみ。ネットワーク権限なし。
- ファイル選択 / 他アプリからの音声ファイル共有（ACTION_SEND）。
- Android MediaExtractor と MediaCodec で最初の音声トラックを読み込み、PCM16 little-endian、16 kHz、モノラルへ変換。WAV、MP3、M4A/AAC、Ogg/Opus、FLACなど、端末のデコーダが対応する形式。独自コンテナは未対応。
- createOnDeviceSpeechRecognizer() でのみ認識する。通常のクラウド用SpeechRecognizerへのフォールバックはしない。
- EXTRA_AUDIO_SOURCE に ParcelFileDescriptor の読み取り側、EXTRA_SEGMENTED_SESSION に EXTRA_AUDIO_SOURCE を指定。書き込み側を閉じてEOFを通知。
- onSegmentResults の確定結果を改行区切りで格納し、確定セグメントごとにアプリ専用ストレージへ逐次自動保存（中断・エラー・強制終了後も「保存済みの結果を回収」から復元可能）。onPartialResults は参考表示のみ。通常の onResults のみ返った場合は要確認として結果を保存できる。
- UTF-8 TXT出力、診断ログの保存（高頻度の開始/終了・暫定・イベントを集約して軽量化）、PCM変換進捗（進捗率・経過時間・推定残り時間）、PCM転送率と音声認識進捗の分離表示、処理速度、エラーコード、セグメント数。
- 最速送信 / 実時間相当の送信を切り替え可能。初期30秒送信停止、送信中60秒無活動、EOF後は最後の認識進捗イベントから60秒無活動（および音声長に応じた最大待機上限）でタイムアウト。
- MediaExtractor / MediaCodec によるデコード・リサンプリングと PCM パイプ送信を有界リングバッファ（2 MiB・バックプレッシャー付き）で並行ストリーミング処理し、一時PCMファイルを作成しない（旧バージョンが残した一時ファイルは起動時に掃除）。元音声は削除しない。

## ビルド

Android Studio でこのディレクトリを開き、Gradle Sync後に実行してください。
JDK 17、Android SDK Platform 35、Android Build Tools、Gradle 8.9、AGP 8.7.3、Kotlin 2.0.21。
Gradle初回セットアップ時には依存関係のダウンロードが必要です。

```bash
# Gradle 8.9 がインストールされている場合
gradle :app:assembleDebug
# Gradle wrapper が同梱されている場合
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## Pixel 7での検証手順

1. 端末の音声認識の言語モデル（日本語）を事前に利用可能にする。対応確認ボタンで installedOnDeviceLanguages 等を確認。サービスが対応確認API自体を実装していない場合もある。
2. 自分の声で、例えば「紫の箱に入った三本の鉛筆」「最後の確認用の文は京都の時計です」のような特徴的な文を録音しておく。前後に無音をいれるとよい。
3. 機内モードにして Wi-Fi もオフにする。
4. アプリを開き、録音を指定して開始。RECORD_AUDIO許可を求められた場合は許可する（SpeechRecognizerの要求）。実行時にはマイクに話しかけず、できるだけ静かな場所で試す。
5. 結果が録音内容に一致するか、最後の文まで認識されるかを確認。最速送信で失敗したら低速互換モードでも試す。
6. 診断ログをTXT保存。短い音声（10〜30秒）→ 5分 → 30分 → 1時間と段階的に検証。
7. 空の音声・長い無音・未対応ファイル・認識中の中断も検証する。

### 判定の考え方

- 機内モードで録音固有の文が一致し、全PCM送信、EOF、onSegmentResults、onEndOfSegmentedSession が確認できれば、標準APIでオフラインの外部ファイル認識が成立した強い証拠になる。
- PCMをパイプに書けたという事実だけでは、サービスが全PCMを認識した証拠にならない。文字起こし内容と末尾の照合が必須。
- onResultsのみで終了、途中終了、送信停止、言語モデル未導入等はログから切り分ける。
- EXTRA_AUDIO_SOURCE は認識サービスによって無視され、マイクへ戻る可能性がある。アプリからマイク使用を完全に排除できるとは限らない。権限を要するのは標準APIの仕様。
- INTERNET権限を持たないアプリでも、OSの音声認識サービスには別の権限がある。従ってオフライン動作は機内モードで実証する。
- Tensor G2 TPU使用の直接指定・実証はできない。標準サービスの内部実装に依存する。TPU使用については別途端末側の計測が必要。

## 検証版の制限

- 画面を開いて処理する方式。画面を消さない設定を処理中に適用。バックグラウンド常駐、再開、キュー、自動連携は後続開発。
- 単一セッションで長時間入力できるかを検証するため、音声を意図的に分割する処理・VADは未実装。
- デコーダ対応外の形式、PCMの不正なフレーム、端末側の認識セッション時間制限はエラーになる場合がある。
- 単純な平均化によるリサンプリング。検証用で高品質なフィルタではない。
- タイムスタンプ、話者分離、出力の自動アップロード、ファイル自動削除は対象外。
- 端末側のモデルが未導入ならオフライン認識は成立しない。このアプリ自身はモデルを配布・取得しない。

## 公式仕様

- https://developer.android.com/reference/android/speech/SpeechRecognizer
- https://developer.android.com/reference/android/speech/RecognizerIntent#EXTRA_AUDIO_SOURCE
- https://developer.android.com/reference/android/speech/RecognizerIntent#EXTRA_SEGMENTED_SESSION
- https://developer.android.com/reference/android/speech/RecognitionListener

## この配布版のビルド確認

GradleのAndroid Gradle Plugin取得に失敗した環境でもAPKを作れるよう、代替ビルドスクリプトを同梱しています。SDK Platform 35 / Build Tools 35.0.0、Gradle 8.9の展開済みディレクトリ、Java、zip/unzip が必要です。

```bash
export ANDROID_HOME=/path/to/android-sdk
export GRADLE_HOME=/path/to/gradle-8.9
./build-standalone.sh
adb install -r build/standalone/LocalTranscriber-debug.apk
```

配布APKは上記と同じ Kotlin 1.9.23コンパイラ・D8・AAPT2・apksigner によるビルドで生成し、署名とAPKの構造を検査しました。Gradle/AGPの通常ビルド設定は同梱しますが、この環境では依存関係取得ができなかったため通常ビルドは未検証です。Android実機での起動・認識は未検証です。APKは検証用のデバッグ鍵で署名しており、手元で別の鍵を使ってビルドしたものへ更新する場合、既存アプリのアンインストールが必要になることがあります。
