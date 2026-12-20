package com.interviewassistant.android

import java.util.Locale
import kotlin.math.roundToInt

internal data class JobSkill(
    val name: String,
    val aliases: List<String>,
    val categoryZh: String,
    val categoryEn: String,
    val suggestionZh: String,
    val suggestionEn: String,
)

internal val JOB_SKILL_CATALOG: List<JobSkill> = listOf(
    JobSkill("Kotlin", emptyList(), "编程语言", "Language",
        "复习 Kotlin 协程、空安全、集合操作与 JVM 互操作，并准备可讲述的真实项目示例。",
        "Review coroutines, null safety, collections and JVM interop, and prepare a real project example."),
    JobSkill("Java", emptyList(), "编程语言", "Language",
        "复习 JVM 内存模型、集合、并发与常用框架原理，并准备真实项目中的使用场景。",
        "Review JVM memory model, collections, concurrency and framework fundamentals with a real project example."),
    JobSkill("Android", listOf("Android SDK"), "移动端", "Mobile",
        "梳理 Activity/Fragment 生命周期、权限、存储与性能优化，并准备真实排障案例。",
        "Review lifecycle, permissions, storage and performance work, with a real troubleshooting case."),
    JobSkill("Jetpack Compose", listOf("Compose"), "移动端", "Mobile",
        "复习状态管理、重组机制、列表性能与无障碍实践，并准备可演示的界面案例。",
        "Review state management, recomposition, list performance and accessibility with a real UI example."),
    JobSkill("Coroutines", listOf("Kotlin Coroutines", "协程"), "移动端", "Mobile",
        "复习协程作用域、取消、异常处理与并发控制，并准备真实异步场景。",
        "Review coroutine scopes, cancellation, exception handling and structured concurrency."),
    JobSkill("Python", emptyList(), "编程语言", "Language",
        "复习数据结构、生成器、异步与常用库，并准备真实脚本或服务案例。",
        "Review data structures, generators, async patterns and common libraries with a real example."),
    JobSkill("C++", listOf("C＋＋"), "编程语言", "Language",
        "复习内存管理、RAII、STL 与并发基础，并准备真实性能优化案例。",
        "Review memory management, RAII, STL and concurrency basics with a real performance example."),
    JobSkill("JavaScript", listOf("JS"), "前端", "Frontend",
        "复习闭包、事件循环、异步编程与模块化，并准备真实前端案例。",
        "Review closures, event loop, async programming and modules with a real frontend example."),
    JobSkill("TypeScript", listOf("TS"), "前端", "Frontend",
        "复习类型系统、泛型、类型收窄与工程配置，并准备真实项目案例。",
        "Review the type system, generics, narrowing and project configuration with a real example."),
    JobSkill("React", listOf("React.js", "ReactJS"), "前端", "Frontend",
        "复习组件模型、状态管理、渲染性能与 Hooks 规则，并准备真实案例。",
        "Review component design, state management, rendering performance and Hooks with a real example."),
    JobSkill("Vue", listOf("Vue.js", "VueJS"), "前端", "Frontend",
        "复习响应式原理、组件通信与性能优化，并准备真实案例。",
        "Review reactivity, component communication and performance with a real example."),
    JobSkill("Node.js", listOf("NodeJS"), "后端", "Backend",
        "复习事件循环、流、错误处理与性能分析，并准备真实服务案例。",
        "Review event loop, streams, error handling and profiling with a real service example."),
    JobSkill("Spring Boot", listOf("SpringBoot", "Spring"), "后端", "Backend",
        "复习自动配置、事务、依赖注入与常见中间件集成，并准备真实业务案例。",
        "Review auto-configuration, transactions, dependency injection and middleware integration."),
    JobSkill("Django", emptyList(), "后端", "Backend",
        "复习 ORM、请求生命周期、权限与性能优化，并准备真实业务案例。",
        "Review ORM, request lifecycle, permissions and performance with a real example."),
    JobSkill("Flask", emptyList(), "后端", "Backend",
        "复习路由、请求上下文、扩展与部署方式，并准备真实服务案例。",
        "Review routing, request context, extensions and deployment with a real service example."),
    JobSkill("REST API", listOf("RESTful", "REST"), "后端", "Backend",
        "复习资源建模、状态码、幂等性、鉴权与版本演进，并准备真实接口设计案例。",
        "Review resource modeling, status codes, idempotency, auth and versioning with a real API example."),
    JobSkill("GraphQL", emptyList(), "后端", "Backend",
        "复习 Schema 设计、Resolver、N+1 问题与缓存策略，并准备真实案例。",
        "Review schema design, resolvers, N+1 issues and caching with a real example."),
    JobSkill("SQL", emptyList(), "数据库", "Database",
        "复习多表查询、索引、执行计划与事务隔离，并准备真实慢查询优化案例。",
        "Review joins, indexes, execution plans and transactions with a real slow-query case."),
    JobSkill("MySQL", emptyList(), "数据库", "Database",
        "复习索引原理、事务隔离、锁与主从复制，并准备真实优化案例。",
        "Review indexes, isolation levels, locks and replication with a real optimization case."),
    JobSkill("PostgreSQL", listOf("Postgres"), "数据库", "Database",
        "复习索引类型、MVCC、执行计划与扩展能力，并准备真实案例。",
        "Review index types, MVCC, query plans and extensions with a real example."),
    JobSkill("Redis", emptyList(), "数据库", "Database",
        "复习数据结构、过期策略、持久化、缓存一致性与分布式锁，并准备真实案例。",
        "Review data structures, expiry, persistence, cache consistency and distributed locks."),
    JobSkill("MongoDB", emptyList(), "数据库", "Database",
        "复习文档建模、索引、聚合管道与副本集，并准备真实案例。",
        "Review document modeling, indexes, aggregation and replica sets with a real example."),
    JobSkill("Elasticsearch", listOf("ES"), "数据库", "Database",
        "复习倒排索引、分词、查询与聚合、集群与调优，并准备真实检索案例。",
        "Review inverted indexes, analyzers, queries, aggregations and tuning with a real search case."),
    JobSkill("Kafka", emptyList(), "中间件", "Middleware",
        "复习分区、副本、消费组、消息顺序与幂等，并准备真实消息场景。",
        "Review partitions, replicas, consumer groups, ordering and idempotence with a real example."),
    JobSkill("RabbitMQ", emptyList(), "中间件", "Middleware",
        "复习交换机类型、确认机制、死信队列与消息可靠性，并准备真实案例。",
        "Review exchange types, acknowledgements, dead-letter queues and reliability with a real example."),
    JobSkill("消息队列", listOf("Message Queue", "MQ"), "中间件", "Middleware",
        "复习削峰填谷、解耦、顺序与重复消费处理，并准备真实案例。",
        "Review buffering, decoupling, ordering and duplicate handling with a real example."),
    JobSkill("Docker", emptyList(), "运维", "DevOps",
        "复习镜像分层、容器网络、资源限制与多阶段构建，并准备真实部署案例。",
        "Review image layers, container networking, limits and multi-stage builds with a real example."),
    JobSkill("Kubernetes", listOf("K8s"), "运维", "DevOps",
        "复习 Pod、Deployment、Service、探针与排障，并准备真实集群案例。",
        "Review Pods, Deployments, Services, probes and troubleshooting with a real cluster example."),
    JobSkill("CI/CD", listOf("CICD", "持续集成", "持续交付"), "运维", "DevOps",
        "复习流水线设计、缓存、测试门禁与发布回滚，并准备真实改进案例。",
        "Review pipelines, caching, quality gates and rollback with a real improvement example."),
    JobSkill("Git", emptyList(), "工程效能", "Engineering",
        "复习分支策略、合并与变基、冲突处理和代码评审流程，并准备真实协作案例。",
        "Review branching, merge vs rebase, conflict resolution and code review with a real example."),
    JobSkill("Linux", emptyList(), "运维", "DevOps",
        "复习常用命令、进程与网络排查、权限和 Shell 脚本，并准备真实排障案例。",
        "Review commands, process/network troubleshooting, permissions and shell scripts."),
    JobSkill("AWS", listOf("Amazon Web Services"), "云服务", "Cloud",
        "复习核心计算、存储、网络与权限模型，并准备真实云上架构案例。",
        "Review core compute, storage, networking and IAM with a real cloud architecture example."),
    JobSkill("Azure", emptyList(), "云服务", "Cloud",
        "复习核心计算、存储、网络与权限模型，并准备真实云上架构案例。",
        "Review core compute, storage, networking and identity with a real cloud example."),
    JobSkill("阿里云", listOf("Alibaba Cloud", "Aliyun"), "云服务", "Cloud",
        "复习常用云产品、网络与权限模型，并准备真实上云案例。",
        "Review common cloud products, networking and permissions with a real cloud example."),
    JobSkill("微服务", listOf("Microservices", "Microservice"), "架构", "Architecture",
        "复习服务拆分、治理、链路追踪与容错，并准备真实拆分或治理案例。",
        "Review service boundaries, governance, tracing and resilience with a real case."),
    JobSkill("分布式系统", listOf("Distributed Systems", "Distributed System", "分布式"), "架构", "Architecture",
        "复习一致性、可用性、分区容错与分布式事务取舍，并准备真实案例。",
        "Review consistency, availability, partitioning and distributed transactions with a real case."),
    JobSkill("高并发", listOf("High Concurrency", "High Throughput"), "架构", "Architecture",
        "复习限流、降级、缓存、异步化与容量评估，并准备真实压测或优化案例。",
        "Review rate limiting, degradation, caching, async processing and capacity planning."),
    JobSkill("系统设计", listOf("System Design", "架构设计"), "架构", "Architecture",
        "练习从需求、容量、数据模型到扩展性的完整设计表达，并准备真实架构案例。",
        "Practice end-to-end design from requirements and capacity to data model and scaling."),
    JobSkill("单元测试", listOf("Unit Testing", "Unit Test", "测试"), "质量", "Quality",
        "复习测试分层、边界用例、Mock 策略与回归保障，并准备真实测试改进案例。",
        "Review test layers, edge cases, mocking and regression safety with a real example."),
    JobSkill("性能优化", listOf("Performance Optimization", "性能调优"), "质量", "Quality",
        "复习指标定义、 profiling、瓶颈定位与优化验证，并准备真实量化案例。",
        "Review metrics, profiling, bottleneck analysis and verification with a real measured case."),
    JobSkill("数据结构", listOf("Data Structures"), "基础", "Fundamentals",
        "复习常见结构的时间/空间复杂度与适用场景，并配合刷题巩固。",
        "Review complexity and use cases of common structures, and practice problems."),
    JobSkill("算法", listOf("Algorithms"), "基础", "Fundamentals",
        "按题型复习高频算法与复杂度分析，并练习口述解题思路。",
        "Review high-frequency algorithm patterns and practice explaining solutions aloud."),
    JobSkill("机器学习", listOf("Machine Learning", "ML"), "算法", "ML",
        "复习常见模型、评估指标、过拟合与特征工程，并准备真实项目案例。",
        "Review common models, metrics, overfitting and feature engineering with a real project example."),
    JobSkill("PyTorch", emptyList(), "算法", "ML",
        "复习张量操作、训练循环、数据加载与调试技巧，并准备真实训练案例。",
        "Review tensors, training loops, data loading and debugging with a real training example."),
    JobSkill("TensorFlow", emptyList(), "算法", "ML",
        "复习计算图、模型训练与部署流程，并准备真实项目案例。",
        "Review model training and deployment workflows with a real project example."),
    JobSkill("Golang", listOf("Go语言", "Go 语言"), "编程语言", "Language",
        "复习 Goroutine、Channel、调度与内存模型，并准备真实并发案例。",
        "Review goroutines, channels, scheduling and memory model with a real concurrency example."),
)

internal fun jobSkillMatchesAlias(text: String, alias: String): Boolean {
    if (alias.isBlank() || text.isBlank()) return false
    if (alias.any { it.code > 127 }) return text.contains(alias, ignoreCase = true)
    val escaped = Regex.escape(alias)
    val pattern = Regex("(?<![A-Za-z0-9_+#.])$escaped(?![A-Za-z0-9_+#.])", RegexOption.IGNORE_CASE)
    return pattern.containsMatchIn(text)
}

internal fun jobSkillPresent(text: String, skill: JobSkill): Boolean =
    skill.aliases.any { jobSkillMatchesAlias(text, it) } || jobSkillMatchesAlias(text, skill.name)

internal fun jobTextContainsTerm(text: String, term: String): Boolean {
    val cleaned = term.trim()
    if (cleaned.isEmpty() || text.isBlank()) return false
    val catalogSkill = JOB_SKILL_CATALOG.firstOrNull { skill ->
        skill.name.equals(cleaned, ignoreCase = true) || skill.aliases.any { it.equals(cleaned, ignoreCase = true) }
    }
    if (catalogSkill != null) return jobSkillPresent(text, catalogSkill)
    if (cleaned.any { it.code > 127 }) return text.contains(cleaned, ignoreCase = true)
    return Regex("(?<![A-Za-z0-9_+#.])${Regex.escape(cleaned)}(?![A-Za-z0-9_+#.])", RegexOption.IGNORE_CASE)
        .containsMatchIn(text)
}

internal fun extractJobSkills(text: String): List<JobSkill> {
    if (text.isBlank()) return emptyList()
    val lower = text.lowercase(Locale.ROOT)
    return JOB_SKILL_CATALOG.mapNotNull { skill ->
        if (!jobSkillPresent(text, skill)) return@mapNotNull null
        val indexes = (skill.aliases + skill.name).map { alias -> lower.indexOf(alias.lowercase(Locale.ROOT)) }
            .filter { it >= 0 }
        skill to (indexes.minOrNull() ?: Int.MAX_VALUE)
    }.sortedBy { it.second }.map { it.first }
}

internal data class JobMatchLocalResult(
    val score: Int,
    val matchedSkills: List<String>,
    val gapSkills: List<String>,
    val summary: String,
    val gapReport: String,
)

internal data class JobIntroductionsLocal(
    val short: String,
    val medium: String,
    val long: String,
)

internal fun analyzeJobMatchLocally(resumeText: String, jdText: String): JobMatchLocalResult {
    val zh = jobAnalysisUsesChinese(jdText, resumeText)
    val jdSkills = extractJobSkills(jdText)
    val resumeSkillNames = extractJobSkills(resumeText).map { it.name }.toSet()
    val matched = jdSkills.filter { it.name in resumeSkillNames }
    val gaps = jdSkills.filterNot { it.name in resumeSkillNames }
    val score = when {
        jdSkills.isEmpty() || resumeText.isBlank() -> 0
        else -> ((matched.size * 100.0) / jdSkills.size).roundToInt().coerceIn(0, 100)
    }
    val summary = when {
        jdText.isBlank() -> if (zh) "请先填写岗位 JD，再进行简历匹配分析。" else "Add a job description before matching your resume."
        resumeText.isBlank() -> if (zh) "尚未选择简历。请先在「本场资料」导入并选择简历，再进行匹配分析。" else "No resume selected. Import and select a resume in Materials first."
        jdSkills.isEmpty() -> if (zh) "未在 JD 中识别到内置技能词表中的技能关键词；可补充 JD 或使用 AI 分析。" else "No skills from the built-in catalog were found in the JD; refine the JD or use AI analysis."
        else -> if (zh) {
            "本地关键词匹配：JD 识别到 ${jdSkills.size} 项技能，简历命中 ${matched.size} 项，待补齐 ${gaps.size} 项。结果仅基于内置技能词表，建议结合 AI 分析核对。"
        } else {
            "Local keyword match: ${jdSkills.size} skills found in the JD, ${matched.size} matched in the resume, ${gaps.size} to close. This uses a built-in skill catalog; use AI analysis for deeper review."
        }
    }
    val gapReport = when {
        jdSkills.isEmpty() -> ""
        gaps.isEmpty() -> if (zh) "未发现内置技能词表中的明显差距；仍需结合岗位要求逐项核对深度与项目证据。" else "No gaps found in the built-in skill catalog; still verify depth and project evidence against the job requirements."
        else -> gaps.mapIndexed { index, skill ->
            if (zh) "${index + 1}. ${skill.name}（${skill.categoryZh}）：${skill.suggestionZh}"
            else "${index + 1}. ${skill.name} (${skill.categoryEn}): ${skill.suggestionEn}"
        }.joinToString("\n")
    }
    return JobMatchLocalResult(score, matched.map { it.name }, gaps.map { it.name }, summary, gapReport)
}

internal fun buildPredictedQuestionsLocally(resumeText: String, jdText: String): String {
    val zh = jobAnalysisUsesChinese(jdText, resumeText)
    if (jdText.isBlank()) {
        return if (zh) "请先填写岗位 JD，再预测技术问题。" else "Add a job description before predicting technical questions."
    }
    val jdSkills = extractJobSkills(jdText)
    val resumeSkillNames = extractJobSkills(resumeText).map { it.name }.toSet()
    val matched = jdSkills.filter { it.name in resumeSkillNames }
    val gaps = jdSkills.filterNot { it.name in resumeSkillNames }
    val ordered = (matched + gaps).distinctBy { it.name }.take(8)
    val questions = mutableListOf<String>()
    ordered.forEach { skill ->
        if (skill.name in resumeSkillNames) {
            questions += if (zh) {
                "请结合简历中的真实经历，说明你用 ${skill.name} 解决过的一个具体问题、你的职责与结果。"
            } else {
                "Using a real resume example, describe a problem you solved with ${skill.name}, your responsibility and the result."
            }
        } else {
            questions += if (zh) {
                "${skill.name} 的核心原理或关键机制是什么？如果岗位需要用到，你会如何快速上手并验证效果？"
            } else {
                "What are the core principles of ${skill.name}, and how would you get up to speed and verify results if the role requires it?"
            }
        }
    }
    questions += if (zh) {
        listOf(
            "请介绍一个与目标岗位最相关的真实项目：背景、你的职责、关键动作和结果分别是什么？",
            "请说明一次你在项目中遇到的技术难点、排查过程和最终效果。",
        )
    } else {
        listOf(
            "Walk through a real project most relevant to this role: context, your responsibility, key actions and results.",
            "Describe a technical challenge you faced, how you diagnosed it and the outcome.",
        )
    }
    return questions.take(12).mapIndexed { index, question -> "${index + 1}. $question" }.joinToString("\n")
}

internal fun buildSelfIntroductionsLocally(resumeText: String): JobIntroductionsLocal {
    val zh = jobAnalysisUsesChinese(resumeText)
    val sentences = extractResumeSentences(resumeText)
    if (sentences.isEmpty()) {
        val message = if (zh) "请先在「本场资料」导入并选择简历，再生成自我介绍。" else "Import and select a resume in Materials before generating an introduction."
        return JobIntroductionsLocal(message, message, message)
    }
    val shortBudget = if (zh) 160 else 280
    val mediumBudget = if (zh) 420 else 680
    val longBudget = if (zh) 900 else 1_400
    fun takeWithin(budget: Int): String {
        val builder = StringBuilder()
        for (sentence in sentences) {
            if (builder.isNotEmpty() && builder.length + sentence.length > budget) break
            if (builder.isNotEmpty()) builder.append(if (zh) "" else " ")
            builder.append(sentence)
            if (builder.length >= budget) break
        }
        return builder.toString().ifBlank { sentences.first() }
    }
    return JobIntroductionsLocal(takeWithin(shortBudget), takeWithin(mediumBudget), takeWithin(longBudget))
}

internal fun buildAskQuestionsLocally(job: JobTarget): String {
    val zh = jobAnalysisUsesChinese(job.title, job.jdText, job.company.industry, job.company.notes, job.notes)
    val skills = extractJobSkills(job.jdText).take(3)
    val questions = mutableListOf<String>()
    if (zh) {
        questions += "关于这个岗位，入职后前 3–6 个月最核心的目标和衡量标准是什么？"
        questions += "团队目前的技术栈、协作流程和代码评审方式是怎样的？"
        skills.forEach { skill ->
            questions += "团队在 ${skill.name} 上的使用场景和深度如何？这个岗位会参与哪些相关模块？"
        }
        if (job.company.industry.isNotBlank()) {
            questions += "公司在 ${job.company.industry.take(40)} 方向的业务规划中，这个岗位会承担哪些具体职责？"
        }
        if (job.company.notes.isNotBlank()) {
            questions += "关于我记录的公司关注点（${job.company.notes.take(60)}），想了解团队目前的实际情况和后续计划。"
        }
        questions += when (job.stage) {
            JobStage.SAVED, JobStage.APPLIED, JobStage.SCREENING -> "想了解这个岗位的面试流程、后续环节和反馈周期。"
            JobStage.INTERVIEW_1, JobStage.INTERVIEW_2, JobStage.FINAL -> "想了解团队如何评估这个岗位的绩效，以及新人前期的支持与成长路径。"
            JobStage.HR -> "想了解岗位的绩效评估周期、晋升路径和团队文化。"
            JobStage.OFFER -> "想确认岗位的职责边界、试用期目标和入职后的主要协作对象。"
            JobStage.CLOSED -> "如果后续还有合作机会，想了解团队对该岗位的能力期望有哪些优先级。"
        }
    } else {
        questions += "What are the most important goals and success measures for this role in the first 3–6 months?"
        questions += "How does the team currently organize its tech stack, collaboration workflow and code reviews?"
        skills.forEach { skill ->
            questions += "How deeply does the team use ${skill.name}, and which related modules would this role own?"
        }
        if (job.company.industry.isNotBlank()) {
            questions += "How does this role contribute to the company's plans in ${job.company.industry.take(40)}?"
        }
        if (job.company.notes.isNotBlank()) {
            questions += "Regarding my note about the company (${job.company.notes.take(60)}), what is the current situation and what comes next?"
        }
        questions += when (job.stage) {
            JobStage.SAVED, JobStage.APPLIED, JobStage.SCREENING -> "What are the interview steps, next stages and expected feedback timeline?"
            JobStage.INTERVIEW_1, JobStage.INTERVIEW_2, JobStage.FINAL -> "How is performance evaluated for this role, and what onboarding support is provided?"
            JobStage.HR -> "What are the performance review cycle, growth path and team culture like?"
            JobStage.OFFER -> "What are the role boundaries, probation goals and key collaborators after joining?"
            JobStage.CLOSED -> "If there are future opportunities, what capabilities does the team prioritize for this role?"
        }
    }
    return questions.take(8).mapIndexed { index, question -> "${index + 1}. $question" }.joinToString("\n")
}

internal data class StarSource(val name: String, val text: String)

internal fun buildStarSources(
    resumeName: String,
    resumeText: String,
    projects: List<ProjectDocument>,
): List<StarSource> = buildList {
    projects.filter { it.text.isNotBlank() }.take(6).forEach { add(StarSource(it.name.ifBlank { "项目资料" }, it.text)) }
    if (resumeText.isNotBlank()) add(StarSource(resumeName.ifBlank { "简历" }, resumeText))
}

internal fun buildStarStoriesLocally(
    resumeName: String,
    resumeText: String,
    projects: List<ProjectDocument>,
): String {
    val sources = buildStarSources(resumeName, resumeText, projects).take(4)
    val zh = jobAnalysisUsesChinese(resumeText, projects.joinToString(" ") { it.text })
    if (sources.isEmpty()) {
        return if (zh) "尚未选择简历或项目资料，无法生成真实 STAR 素材；请先导入并选择真实简历/项目材料。" else "No resume or project material selected. Import and select real materials first."
    }
    val header = if (zh) {
        "以下素材仅摘录自你提供的真实简历/项目材料原文，未补写任何经历或数据；缺失项请用真实经历补充。"
    } else {
        "The following material only excerpts your real resume/project sources; no experience or metrics were invented. Fill missing fields with real details only."
    }
    val stories = sources.map { source ->
        val sentences = extractResumeSentences(source.text).take(12)
        val actionPattern = Regex("(?i)(负责|主导|设计|实现|开发|重构|搭建|优化|排查|解决|推动|引入|编写|implemented|designed|built|developed|led|optimized|migrated|refactored|created|engineered|resolved)")
        val resultPattern = Regex("(?i)(%|ms|提升|提高|降低|减少|缩短|增长|节省|上线|转化|throughput|latency|reduced|improved|increased|decreased|saved|faster|grew|launched|delivered)")
        val result = sentences.firstOrNull { resultPattern.containsMatchIn(it) }
        val action = sentences.firstOrNull { it != result && actionPattern.containsMatchIn(it) }
        val rest = sentences.filter { it != result && it != action }
        val situation = rest.getOrNull(0)
        val task = rest.getOrNull(1)
        val missing = if (zh) "原始材料未提及（请补充真实内容，不要编造）" else "Not stated in the source (add real details only)"
        val evidence = listOfNotNull(situation, task, action, result).distinct().joinToString(if (zh) "" else " ")
        val builder = StringBuilder()
        builder.append(if (zh) "项目/来源：" else "Project/Source: ").append(source.name).append("\n")
        builder.append("S: ").append(situation ?: missing).append("\n")
        builder.append("T: ").append(task ?: missing).append("\n")
        builder.append("A: ").append(action ?: missing).append("\n")
        builder.append("R: ").append(result ?: missing).append("\n")
        builder.append(if (zh) "证据（原文摘录）：" else "Evidence (verbatim): ")
        builder.append(evidence.ifBlank { missing })
        builder.toString()
    }
    return (listOf(header) + stories).joinToString("\n\n").take(JOB_ANALYSIS_MAX_OUTPUT_CHARS)
}

private fun extractResumeSentences(text: String): List<String> {
    if (text.isBlank()) return emptyList()
    val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
    val raw = normalized.split(Regex("(?<=[。！？!?;；])|\\n+"))
    return raw.asSequence()
        .map { it.trim().trimStart('-', '*', '•', '·', ' ').trim() }
        .filter { it.length >= 4 }
        .filterNot { line ->
            Regex("^[\\w.+-]+@[\\w.-]+\\.[A-Za-z]{2,}$").matches(line) ||
                Regex("^https?://\\S+$").matches(line) ||
                Regex("^[+\\d()\\-\\s]{7,}$").matches(line)
        }
        .distinct()
        .take(30)
        .toList()
}
