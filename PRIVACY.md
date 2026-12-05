# Privacy and data flow

The app stores extracted resume and project text, job descriptions, and provider settings in Android app-private storage. Resume text, project text, and job descriptions are not additionally encrypted by the app. Provider secrets are encrypted with Android Keystore-backed keys. The local Wireless ADB private identity is encrypted with an Android Keystore-backed AES-GCM key; its public host certificate is stored separately. Current transcripts and interview question/answer history are kept in memory. Users can remove persistent local data through Android app storage controls.

Network requests occur only when the corresponding feature is used:

* The selected text provider receives selected resume context, the job description, current question, retrieved local project excerpts, and recent interview context when asking for an answer. Explicit resume/project AI summaries also send the corresponding document text. Text requests use Chat Completions or Anthropic Messages according to the provider. Selecting, searching and editing models in settings are local operations. If DeepSeek is selected for transcription, audio segments are sent for recognition at `https://api.deepseek.com/v1/tools/asr` using the separately saved DeepSeek ASR key. Generation and transcription may incur service fees.
* Doubao receives captured audio while its streaming transcription is explicitly started and configured.
* When local offline transcription is explicitly selected, PCM is processed on-device by SenseVoice and is not sent to an ASR network service. Imported weights are stored in app-private no-backup storage; AI answers still use the configured text provider when requested.
* Optional remote question retrieval, when configured and enabled by the user, receives only the current question (up to 800 characters) at `/api/ask`; it does not receive resumes, job descriptions, credentials, project documents, or conversation history. Health checks request `/health`.
* Local project retrieval, document import, offline preview, and audio capture do not themselves contact a cloud service.

Remote question retrieval is off in a fresh install. Its URL is entered and stored on-device, with a legacy build-time URL used only as a migration default. HTTP and HTTPS URLs are accepted; the app's Android network policy allows cleartext traffic, so an HTTP connection is not encrypted. Retrieval sends only the current question (at most 800 characters), has a two-second timeout, and falls back to the regular answer flow if unavailable.

Embedded wireless ADB contacts only this phone's wireless debugging service. Android DNS-SD discovery may send local-network queries; manual input accepts local service ports only. The pairing code is used in memory from the notification reply. The app stores the public host certificate separately from the private key encrypted with an Android Keystore-protected AES-GCM key. Forgetting the local identity does not remove a record from Android Settings.

Phone capture runs after the user starts capture or assist through embedded ADB or the explicitly selected Shizuku fallback. Bundled scrcpy processes playback audio on the phone and relays it over an authenticated loopback socket. Capture-only never starts a transcription provider. The optional PowerShell bridge is a developer tool that requires explicit use.

The Android file picker supports PDF, DOCX, TXT, and Markdown for resumes and project documents. PDF text extraction does not perform OCR. Imported document text remains in app-private storage until removed or app data is cleared. Online summary and answer actions send document content as described above.

Network providers have their own privacy policies, retention practices, and fees. Review them before entering personal information or configuring credentials. This project does not operate a hosted service.
