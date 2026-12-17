# 本地技术词库与识别后保守纠错（独立模块）

## 1. 功能定位与明确边界

本模块按「**内置标准技术词 + 本场资料本地提词 + 人工添加/确认别名，本地保存且保留原始转写**」实现，属于**识别后文本层（post-ASR）保守纠错与本地词库管理**：

- **不是** SenseVoice 模型级 hotwords 注入，也不更换当前离线 ASR 模型。
- **不调用**任何大模型（LLM）或收费 API，不联网上传简历、JD、项目资料或转写文本。
- **始终保留原文**：`TechnicalVocabularyCorrectionResult` 同时输出 `originalText`、`suggestedText` 与 `matches`（含原文片段、替换结果、匹配依据与同句技术语境证据）。
- **默认零自动学习**：不从原始 ASR 误识别自动学习别名；默认内置词库所有词条 `aliases` 均为空。

## 2. 内置 158 词条复核与来源范围

内置资产位于 [`app/src/main/assets/technical_vocabulary_seed.json`](../app/src/main/assets/technical_vocabulary_seed.json)：

- **数量与分类**：共 158 条标准词（`ai` 32、`backend` 38、`cloud` 29、`database` 19、`frontend` 17、`mobile` 23）。
- **复核结果**：
  - 大小写不敏感去重：0 重复；稳定 ID 全部唯一。
  - 规范大小写：保留各领域标准拼写（如 `MySQL`、`Spring Boot`、`gRPC`、`pgvector`、`vLLM`、`sherpa-onnx`、`Node.js`、`B+ Tree`、`CI/CD`）。
  - 歧义标注：已对 35 条与普通英文词或短缩写高度重叠的词条标记 `ambiguous: true`（例如 `Go`、`Rust`、`Room`、`Spring`、`Flow`、`REST`、`SQL`、`Service`、`Secret`、`Pod`、`React`、`Agent`、`Whisper`、`ACID`、`AI`、`RAG` 等），避免在普通语句中误替换。
  - 默认别名：158 条均为 `aliases: []`，不含任何未确认的同音或拼写别名。
- **来源范围说明（不夸大核验范围）**：词库整理自管理方收集的种子清单及常见 6 个技术领域标准命名，参考链接范围包括：
  - `https://spring.io/projects/spring-cloud/`
  - `https://redis.io/docs/latest/develop/data-types/`
  - `https://kubernetes.io/docs/concepts/overview/components/`
  - **重要声明**：不宣称对全部 158 条词条逐条完成了网页核验。

## 3. 核心组件与文件清单

- [`TechnicalVocabularyModels.kt`](../app/src/main/java/com/interviewassistant/android/TechnicalVocabularyModels.kt)：词条、别名、分类、状态、边界常量与校验工具。
- [`TechnicalVocabularyStore.kt`](../app/src/main/java/com/interviewassistant/android/TechnicalVocabularyStore.kt)：内置资产加载、应用私有目录原子持久化（`filesDir/technical_vocabulary/vocabulary_v1.json`，`.tmp` 落盘 fsync + `.bak` 失败保旧 + schema v1 兼容校验）、有界 JSON 导出与导入预览确认编解码器。
- [`TechnicalVocabularyMatcher.kt`](../app/src/main/java/com/interviewassistant/android/TechnicalVocabularyMatcher.kt)：离线保守匹配引擎（长词优先、英文完整词边界、歧义词保护、同音/模糊别名强制人工确认 + 同句技术语境约束）及 `TechnicalVocabularyIntegration` 接入契约。
- [`TechnicalVocabularyExtractor.kt`](../app/src/main/java/com/interviewassistant/android/TechnicalVocabularyExtractor.kt)：本机资料提词器（仅接收内存传入文本、脱敏 URL/邮箱/长数字、默认输出 `PENDING_CONFIRMATION` 待确认候选，绝不自动启用）。
- [`TechnicalVocabularyController.kt`](../app/src/main/java/com/interviewassistant/android/TechnicalVocabularyController.kt)：词库管理状态与 CRUD/提词/导入导出/保守测试协调器。
- [`TechnicalVocabularyScreen.kt`](../app/src/main/java/com/interviewassistant/android/TechnicalVocabularyScreen.kt)：沿用 Scheme B 主题与 48dp 触控规范的 Compose 管理页组件。
- 专用中英资源：[`strings_technical_vocabulary.xml` (EN)](../app/src/main/res/values/strings_technical_vocabulary.xml)、[`strings_technical_vocabulary.xml` (ZH-CN)](../app/src/main/res/values-zh-rCN/strings_technical_vocabulary.xml)。

## 4. OpenCode 后续集成契约

当前分支仅新增独立模块文件，**未修改** `MainActivity.kt`、`InterviewViewModel.kt`、`TechnicalTermNormalizer.kt`、`QuestionQueue.kt` 及既有 `strings.xml`，以避免与实时自动提交修复产生竞争。待 OpenCode 集成时仅需接入以下两个契约：

### 4.1 管理页入口

```kotlin
val vocabularyController = remember(context) {
    TechnicalVocabularyController.create(context)
}

TechnicalVocabularyScreen(
    controller = vocabularyController,
    sessionMaterialText = currentSessionMaterialText, // 可选：仅传内存中的简历/JD/项目文本
    onBack = { /* 返回上级页面 */ },
    onExportJsonToExternal = null, // 可选：接入 SAF 导出
    onRequestExternalImportJson = null, // 可选：接入 SAF 选择 JSON 文本
)
```

### 4.2 `normalizeTechnicalTerms` 接入契约

```kotlin
val result: TechnicalVocabularyCorrectionResult =
    TechnicalVocabularyIntegration.normalizeTranscript(
        text = rawTranscript,
        entries = vocabularyController.activeEntries(),
        contextHints = sessionContextHints,
    )
// result.originalText   -> 始终保留原始转写
// result.suggestedText  -> 保守纠错建议文本
// result.matches        -> 每条替换的原文片段、规范词、匹配依据与语境证据
```

准备页“本地技术词库”入口使用应用级共享 controller；实时转写 collector 对提交给答案队列的文本副本应用启用词条与 legacy `normalizeTechnicalTerms` 规则。`TranscriptState.finalized` 保持 ASR 原文不变；从简历、JD、项目材料提取的候选需要用户显式确认后才参与纠错。

独立调用时，如需兼容保留现有 `normalizeTechnicalTerms` 规则，也可使用：

```kotlin
val result = TechnicalVocabularyIntegration.normalizeWithOptionalLegacy(
    text = rawTranscript,
    entries = vocabularyController.activeEntries(),
    contextHints = sessionContextHints,
    legacyNormalizer = ::normalizeTechnicalTerms,
)
```

### 4.3 口语技术词、自我介绍与低置信手改

- 保守别名会把 `JUC`、`J U C`、`j.u.c` 等写法在词边界内归一为规范词 `JUC`；`TranscriptState.finalized` 与纠错结果中的原始文本保持不变，供界面查看和手动核对。词边界规则不会把 `true`、`Jack` 等普通英文词改写成 `JUC`。
- 识别低置信或纠错不符合预期时，可在实时页「转写与手动输入」直接手改问题并提交；手动提交优先使用手工输入的最新问题，不会被旧转写或旧题覆盖。
- 开场口语请求（如 `Self-introduction`、`The first question, please do a self-introduction in English.`、`Please introduce yourself in English.`）按一般问题/项目意图识别，避免被当作陈述忽略后手动提交回到旧题。

## 5. 已知限制

1. **非模型级热词偏置**：本地词库在 ASR 之后提供保守纠错；没有向 SenseVoice 模型注入 hotwords。纯同音识别误差只有在用户确认别名并满足技术语境时才会改写答案队列副本。
2. **仅本地离线验证**：词库集成已完成离线编译、单测、assemble 与 lint；合并候选尚未真机安装运行，未执行 `connectedAndroidTest`。本次 JUC 与自我介绍识别仅通过 JVM 回归与编译验证，真实设备/不同口音 ASR 输出以及手动改词后的完整付费回答链路未在真机验证。
