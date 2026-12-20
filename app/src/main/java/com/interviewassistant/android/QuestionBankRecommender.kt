package com.interviewassistant.android

import java.util.Locale
import kotlin.jvm.JvmName

internal enum class QuestionBankRecommendationState {
    OK,
    EMPTY_PROFILE,
    NO_MATCH,
}

internal data class RecommendedBankCategory(
    val id: String,
    val title: String,
    val libraryId: String = "",
    val libraryName: String = "",
    val score: Double,
    val matchedJdTerms: List<String> = emptyList(),
    val matchedResumeTerms: List<String> = emptyList(),
    val questionCount: Int = 0,
    val matchedQuestionCount: Int = 0,
) {
    val documentId: String get() = id
}

internal data class RecommendedBankQuestion(
    val id: String,
    val libraryId: String = "",
    val libraryName: String = "",
    val documentId: String = "",
    val categoryTitle: String = "",
    val title: String,
    val questionPreview: String = "",
    val content: String,
    val score: Double,
    val matchedJdTerms: List<String> = emptyList(),
    val matchedResumeTerms: List<String> = emptyList(),
    val locator: String = "",
    val attribution: String = "",
) {
    val category: String get() = categoryTitle
    val question: String get() = questionPreview
}

internal data class QuestionBankRecommendation(
    val state: QuestionBankRecommendationState,
    val categories: List<RecommendedBankCategory> = emptyList(),
    val questions: List<RecommendedBankQuestion> = emptyList(),
    val matchedJdTerms: List<String> = emptyList(),
    val matchedResumeTerms: List<String> = emptyList(),
    val candidateQuestionCount: Int = 0,
) {
    val status: QuestionBankRecommendationState get() = state
    val hasResults: Boolean
        get() = state == QuestionBankRecommendationState.OK && questions.isNotEmpty()
}

internal data class QuestionBankTerm(
    val key: String,
    val display: String,
    val weight: Double,
)

/**
 * Deterministic, offline term extraction shared by the resume/JD profile and the question bank.
 *
 * English tokens are case-insensitive and normalized to canonical display names (for example
 * `spring boot` -> `Spring Boot`, `mysql` -> `MySQL`). Multi-word technical phrases are matched
 * before single tokens so `Spring Boot` is not reduced to `Spring` + `Boot`. Chinese technical
 * terms come from a curated vocabulary plus Han bigrams, with generic resume/JD filler filtered
 * out so recommendations stay focused on technical content. No network or model access is used.
 */
internal object QuestionBankTermExtractor {
    private val urlRegex = Regex("(?i)https?://\\S+|www\\.\\S+")
    private val emailRegex = Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")
    private val englishTokenRegex = Regex("[A-Za-z][A-Za-z0-9_+#.-]*")
    private val hanRunRegex = Regex("[\\u3400-\\u9fff]+")
    private val whitespaceOrHyphenRegex = Regex("[\\s-]+")

    private val englishCanonical: Map<String, String> = mapOf(
        "spring" to "Spring",
        "java" to "Java",
        "kotlin" to "Kotlin",
        "python" to "Python",
        "golang" to "Golang",
        "go" to "Go",
        "android" to "Android",
        "jetpack" to "Jetpack",
        "compose" to "Compose",
        "react" to "React",
        "vue" to "Vue",
        "node.js" to "Node.js",
        "nodejs" to "Nodejs",
        "mysql" to "MySQL",
        "redis" to "Redis",
        "kafka" to "Kafka",
        "rocketmq" to "RocketMQ",
        "rabbitmq" to "RabbitMQ",
        "zookeeper" to "ZooKeeper",
        "elasticsearch" to "Elasticsearch",
        "mongodb" to "MongoDB",
        "postgresql" to "PostgreSQL",
        "postgres" to "Postgres",
        "oracle" to "Oracle",
        "sqlite" to "SQLite",
        "clickhouse" to "ClickHouse",
        "tidb" to "TiDB",
        "hbase" to "HBase",
        "hadoop" to "Hadoop",
        "spark" to "Spark",
        "flink" to "Flink",
        "jvm" to "JVM",
        "jdk" to "JDK",
        "jre" to "JRE",
        "gc" to "GC",
        "g1" to "G1",
        "cms" to "CMS",
        "jit" to "JIT",
        "aot" to "AOT",
        "graalvm" to "GraalVM",
        "kubernetes" to "Kubernetes",
        "k8s" to "K8s",
        "docker" to "Docker",
        "nginx" to "Nginx",
        "istio" to "Istio",
        "envoy" to "Envoy",
        "prometheus" to "Prometheus",
        "grafana" to "Grafana",
        "linux" to "Linux",
        "netty" to "Netty",
        "nio" to "NIO",
        "bio" to "BIO",
        "aio" to "AIO",
        "reactor" to "Reactor",
        "eventloop" to "EventLoop",
        "tcp" to "TCP",
        "udp" to "UDP",
        "http" to "HTTP",
        "https" to "HTTPS",
        "dns" to "DNS",
        "cdn" to "CDN",
        "tls" to "TLS",
        "ssl" to "SSL",
        "grpc" to "gRPC",
        "rpc" to "RPC",
        "rest" to "REST",
        "restful" to "RESTful",
        "api" to "API",
        "sdk" to "SDK",
        "json" to "JSON",
        "protobuf" to "Protobuf",
        "graphql" to "GraphQL",
        "sql" to "SQL",
        "orm" to "ORM",
        "dao" to "DAO",
        "crud" to "CRUD",
        "mybatis" to "MyBatis",
        "mybatis-plus" to "MyBatis-Plus",
        "hibernate" to "Hibernate",
        "jpa" to "JPA",
        "ioc" to "IoC",
        "aop" to "AOP",
        "mvcc" to "MVCC",
        "innodb" to "InnoDB",
        "binlog" to "Binlog",
        "acid" to "ACID",
        "cap" to "CAP",
        "base" to "BASE",
        "ttl" to "TTL",
        "lru" to "LRU",
        "lfu" to "LFU",
        "rdb" to "RDB",
        "aof" to "AOF",
        "lua" to "Lua",
        "bigkey" to "BigKey",
        "bitmap" to "Bitmap",
        "hyperloglog" to "HyperLogLog",
        "sentinel" to "Sentinel",
        "outbox" to "Outbox",
        "hashmap" to "HashMap",
        "concurrenthashmap" to "ConcurrentHashMap",
        "arraylist" to "ArrayList",
        "linkedlist" to "LinkedList",
        "threadlocal" to "ThreadLocal",
        "aqs" to "AQS",
        "cas" to "CAS",
        "volatile" to "volatile",
        "synchronized" to "synchronized",
        "star" to "STAR",
        "ai" to "AI",
        "ml" to "ML",
        "dl" to "DL",
        "nlp" to "NLP",
        "rag" to "RAG",
        "llm" to "LLM",
        "llms" to "LLMs",
        "agent" to "Agent",
        "embedding" to "Embedding",
        "vector" to "Vector",
        "transformer" to "Transformer",
        "fine-tuning" to "Fine-tuning",
        "sft" to "SFT",
        "lora" to "LoRA",
        "vllm" to "vLLM",
        "onnx" to "ONNX",
        "tensorrt" to "TensorRT",
        "cuda" to "CUDA",
        "langchain" to "LangChain",
        "llamaindex" to "LlamaIndex",
        "milvus" to "Milvus",
        "faiss" to "FAISS",
        "hnsw" to "HNSW",
        "bm25" to "BM25",
        "mcp" to "MCP",
        "prompt" to "Prompt",
        "lucene" to "Lucene",
        "c++" to "C++",
        "c#" to "C#",
        "qps" to "QPS",
        "tps" to "TPS",
        "mq" to "MQ",
        "es" to "ES",
        "devops" to "DevOps",
        "aws" to "AWS",
        "azure" to "Azure",
        "gcp" to "GCP",
        "ci" to "CI",
        "cd" to "CD",
        "juc" to "JUC",
        "mybatisplus" to "MyBatisPlus",
        "springboot" to "SpringBoot",
    )

    private data class PhraseSpec(
        val key: String,
        val display: String,
    )

    private fun phraseSpec(phrase: String, display: String): PhraseSpec =
        PhraseSpec(key = normalizeEnglishKey(phrase), display = display)

    private val englishPhrases: List<PhraseSpec> = listOf(
        phraseSpec("spring boot", "Spring Boot"),
        phraseSpec("spring cloud", "Spring Cloud"),
        phraseSpec("spring ai", "Spring AI"),
        phraseSpec("spring mvc", "Spring MVC"),
        phraseSpec("spring security", "Spring Security"),
        phraseSpec("spring data", "Spring Data"),
        phraseSpec("apache kafka", "Apache Kafka"),
        phraseSpec("apache flink", "Apache Flink"),
        phraseSpec("apache spark", "Apache Spark"),
        phraseSpec("apache dubbo", "Apache Dubbo"),
        phraseSpec("react native", "React Native"),
        phraseSpec("vector database", "Vector Database"),
        phraseSpec("large language model", "Large Language Model"),
        phraseSpec("message queue", "Message Queue"),
        phraseSpec("distributed transaction", "Distributed Transaction"),
        phraseSpec("distributed lock", "Distributed Lock"),
        phraseSpec("design pattern", "Design Pattern"),
        phraseSpec("thread pool", "Thread Pool"),
        phraseSpec("connection pool", "Connection Pool"),
        phraseSpec("garbage collection", "Garbage Collection"),
        phraseSpec("class loader", "Class Loader"),
        phraseSpec("load balancer", "Load Balancer"),
        phraseSpec("circuit breaker", "Circuit Breaker"),
        phraseSpec("rate limiting", "Rate Limiting"),
        phraseSpec("read write separation", "Read Write Separation"),
        phraseSpec("cache penetration", "Cache Penetration"),
        phraseSpec("cache breakdown", "Cache Breakdown"),
        phraseSpec("cache avalanche", "Cache Avalanche"),
        phraseSpec("high concurrency", "High Concurrency"),
        phraseSpec("high availability", "High Availability"),
        phraseSpec("machine learning", "Machine Learning"),
        phraseSpec("deep learning", "Deep Learning"),
        phraseSpec("reinforcement learning", "Reinforcement Learning"),
        phraseSpec("computer network", "Computer Network"),
        phraseSpec("operating system", "Operating System"),
        phraseSpec("data structure", "Data Structure"),
        phraseSpec("dynamic programming", "Dynamic Programming"),
        phraseSpec("binary search", "Binary Search"),
        phraseSpec("red black tree", "Red Black Tree"),
        phraseSpec("hash table", "Hash Table"),
        phraseSpec("consistent hashing", "Consistent Hashing"),
        phraseSpec("event loop", "Event Loop"),
        phraseSpec("zero copy", "Zero Copy"),
        phraseSpec("io multiplexing", "IO Multiplexing"),
        phraseSpec("slow query", "Slow Query"),
        phraseSpec("covering index", "Covering Index"),
        phraseSpec("clustered index", "Clustered Index"),
        phraseSpec("secondary index", "Secondary Index"),
        phraseSpec("redo log", "Redo Log"),
        phraseSpec("undo log", "Undo Log"),
        phraseSpec("two phase commit", "Two Phase Commit"),
        phraseSpec("split brain", "Split Brain"),
        phraseSpec("master slave", "Master Slave"),
        phraseSpec("b+ tree", "B+ Tree"),
        phraseSpec("b tree", "B Tree"),
        phraseSpec("llama.cpp", "llama.cpp"),
        phraseSpec("prompt engineering", "Prompt Engineering"),
        phraseSpec("fine tuning", "Fine Tuning"),
    )

    private val phraseDisplay: Map<String, String> = englishPhrases.associate { it.key to it.display }

    private val chineseTerms: List<String> = listOf(
        "缓存一致性", "缓存穿透", "缓存击穿", "缓存雪崩", "缓存淘汰", "淘汰策略", "过期策略", "缓存",
        "分布式缓存", "本地缓存", "持久化", "主从复制", "主从同步", "读写分离", "哨兵模式",
        "分库分表", "水平分表", "垂直分表", "联合索引", "聚集索引", "覆盖索引", "回表",
        "慢查询", "执行计划", "隔离级别", "事务隔离", "数据库", "关系型数据库", "非关系型数据库",
        "消息队列", "顺序消费", "消息堆积", "延迟消息", "事务消息", "死信队列", "消费组",
        "分布式事务", "最终一致性", "强一致性", "一致性", "可用性", "分区容错", "幂等性", "幂等",
        "分布式锁", "分布式系统", "分布式", "微服务架构", "微服务", "服务注册", "服务发现",
        "注册中心", "配置中心", "服务治理", "API网关", "网关", "熔断降级", "熔断", "限流", "降级",
        "负载均衡", "高可用", "高并发", "并发编程", "并发", "多线程", "线程池", "线程安全",
        "线程", "进程", "协程", "异步", "回调", "事件循环", "死锁", "乐观锁", "悲观锁", "读写锁",
        "自旋锁", "锁机制", "原子类", "内存屏障", "内存模型", "可见性", "有序性", "原子性",
        "垃圾回收", "垃圾收集", "类加载器", "类加载", "虚拟机", "堆内存", "栈内存", "元空间",
        "内存泄漏", "内存溢出", "逃逸分析", "性能优化", "性能", "延迟", "吞吐量", "调优",
        "索引", "事务", "回滚", "死锁检测", "游标", "视图", "存储过程", "触发器", "分区",
        "副本", "分片", "倒排索引", "全文检索", "分词", "聚合", "查询优化", "字段",
        "容器", "镜像", "编排", "部署", "监控", "日志", "链路追踪", "容器化", "云原生",
        "中间件", "消息中间件", "架构", "重构", "单元测试", "集成测试", "持续集成",
        "设计模式", "单例模式", "工厂模式", "观察者模式", "代理模式", "策略模式", "适配器模式",
        "责任链模式", "装饰器模式", "模板方法", "依赖注入", "控制反转", "面向对象", "面向切面",
        "反射", "注解", "泛型", "集合", "数组", "链表", "哈希表", "红黑树", "二叉树", "平衡树",
        "跳表", "堆", "队列", "栈", "图", "递归", "回溯", "贪心", "动态规划", "二分查找", "排序",
        "复杂度", "时间复杂度", "空间复杂度", "算法", "数据结构", "计算机网络", "网络协议",
        "三次握手", "四次挥手", "拥塞控制", "滑动窗口", "路由", "子网", "交换机", "协议",
        "序列化", "反序列化", "粘包", "拆包", "编解码", "零拷贝", "内存", "文件系统", "命令",
        "权限", "信号", "管道", "大模型", "大语言模型", "提示词", "提示工程", "向量数据库",
        "向量检索", "向量", "检索增强生成", "检索增强", "微调", "推理", "量化", "蒸馏", "智能体",
        "多模态", "语音识别", "自然语言处理", "机器学习", "深度学习", "神经网络", "注意力机制",
        "召回", "重排", "知识库", "知识图谱", "嵌入", "模型部署", "模型压缩", "批处理",
        "流处理", "实时计算", "离线计算", "数据仓库", "数据湖", "数据同步", "数据一致性",
        "自我介绍", "谈薪", "职业规划", "行为面试", "项目经历", "布隆过滤器", "一致性哈希",
    )

    private val chineseTermSet: Set<String> = chineseTerms.toSet()
    private val chineseTermsByFirstChar: Map<Char, List<String>> = chineseTerms
        .sortedByDescending { it.length }
        .groupBy { it.first() }
    private val maxPhraseWords: Int = englishPhrases.maxOf { phrase ->
        phrase.key.count { it == ' ' } + 1
    }

    private data class LatinToken(
        val raw: String,
        val lower: String,
        val normalized: String,
        val start: Int,
        val end: Int,
    )

    private val englishStopWords: Set<String> = setOf(
        "a", "an", "the", "and", "or", "but", "if", "then", "else", "of", "to", "in", "on", "at",
        "by", "for", "from", "with", "about", "into", "onto", "over", "under", "between", "through",
        "is", "are", "was", "were", "be", "been", "being", "am", "do", "does", "did", "done",
        "have", "has", "had", "will", "would", "shall", "should", "can", "could", "may", "might",
        "must", "need", "needs", "needed", "use", "used", "using", "build", "built", "building",
        "design", "designed", "designing", "develop", "developed", "developing", "development",
        "developer", "developers", "engineer", "engineers", "engineering", "team", "teams",
        "work", "works", "working", "worked", "experience", "experiences", "project", "projects",
        "skill", "skills", "knowledge", "familiar", "familiarity", "proficient", "proficiency",
        "strong", "good", "excellent", "solid", "ability", "able", "responsible", "responsibility",
        "responsibilities", "requirement", "requirements", "preferred", "plus", "years", "year",
        "month", "months", "senior", "junior", "lead", "leader", "manager", "management",
        "company", "companies", "product", "products", "business", "service", "services",
        "system", "systems", "platform", "platforms", "solution", "solutions", "problem",
        "problems", "support", "maintain", "maintenance", "improve", "improvement", "optimize",
        "optimization", "implement", "implementation", "implementing", "create", "creating",
        "write", "writing", "code", "coding", "programming", "software", "application",
        "applications", "technology", "technologies", "technical", "related", "etc", "and/or",
        "we", "you", "your", "our", "my", "they", "their", "it", "its", "this", "that", "these",
        "those", "who", "what", "which", "when", "where", "why", "how", "all", "any", "both",
        "each", "few", "more", "most", "other", "some", "such", "no", "not", "only", "own", "same",
        "than", "too", "very", "just", "also", "well", "new", "old", "based", "including",
        "include", "includes", "across", "within", "without", "per", "via", "e.g", "i.e",
        "master", "bachelor", "degree", "computer", "science", "university", "college", "school",
        "full", "time", "part", "remote", "office", "city", "location", "salary", "benefit",
        "benefits", "welfare", "holiday", "weekend", "travel", "bonus", "stock", "options",
        "resume", "cv", "jd", "job", "description", "interview", "interviews", "position",
        "role", "candidate", "candidates", "hiring", "recruit", "recruitment", "hr",
    )

    private val chineseStopBigrams: Set<String> = setOf(
        "我们", "你们", "他们", "以及", "并且", "或者", "通过", "根据", "基于", "包括", "例如",
        "比如", "如果", "但是", "因为", "所以", "可以", "能够", "需要", "应该", "具有", "拥有",
        "从事", "担任", "主导", "推动", "落地", "建设", "维护", "保障", "提升", "降低", "改善",
        "处理", "分析", "排查", "定位", "熟悉", "掌握", "精通", "了解", "具备", "优先", "以上",
        "相关", "负责", "参与", "进行", "使用", "实现", "开发", "应用", "系统", "设计", "问题",
        "解决", "方案", "业务", "需求", "产品", "技术", "研发", "工程师", "架构师", "高级",
        "资深", "初级", "中级", "实习", "全职", "兼职", "远程", "办公", "福利", "待遇", "薪资",
        "五险", "一金", "双休", "弹性", "上班", "加班", "年假", "绩效", "晋升", "发展", "空间",
        "氛围", "年轻", "活力", "踏实", "认真", "积极", "主动", "责任", "任心", "抗压", "逻辑",
        "思维", "表达", "英语", "读写", "流利", "听说", "日常", "简历", "岗位", "职责", "要求",
        "任职", "招聘", "学历", "本科", "硕士", "博士", "专业", "毕业", "公司", "团队", "项目",
        "经验", "工作", "能力", "沟通", "协作", "学习", "北京", "上海", "深圳", "广州", "杭州",
        "成都", "南京", "武汉", "西安", "苏州", "良好", "较强", "一定", "多年", "至少", "左右",
    )

    private val chineseStopChars: Set<Char> = setOf(
        '的', '了', '和', '与', '及', '在', '有', '是', '为', '等', '中', '对', '并', '或', '将',
        '把', '被', '从', '到', '于', '以', '其', '之', '而', '也', '都', '很', '更', '最', '可',
        '能', '会', '要', '应', '该', '不', '无', '非', '各', '每', '本', '此', '这', '那', '个',
        '们', '者', '啊', '呢', '吗', '吧', '呀', '我', '你', '他', '她', '它', '您', '咱', '着',
        '过', '得', '地', '所', '让', '使', '给', '向', '往', '由', '因', '故', '但', '却', '又',
        '再', '还', '已', '曾', '未', '没', '别', '莫', '勿', '请',
    )

    fun extract(text: String): Map<String, QuestionBankTerm> {
        if (text.isBlank()) return emptyMap()
        val cleaned = emailRegex.replace(urlRegex.replace(text, " "), " ")
        val result = LinkedHashMap<String, QuestionBankTerm>()
        val covered = BooleanArray(cleaned.length)

        // 1. Chinese technical vocabulary, longest match first and non-overlapping.
        var cursor = 0
        while (cursor < cleaned.length) {
            val char = cleaned[cursor]
            if (covered[cursor] || char !in '\u3400'..'\u9fff') {
                cursor += 1
                continue
            }
            val candidates = chineseTermsByFirstChar[char]
            if (candidates == null) {
                cursor += 1
                continue
            }
            val matched = candidates.firstOrNull { term ->
                cursor + term.length <= cleaned.length && cleaned.startsWith(term, cursor)
            }
            if (matched == null) {
                cursor += 1
                continue
            }
            for (position in cursor until cursor + matched.length) covered[position] = true
            result.putIfAbsent(matched, QuestionBankTerm(matched, matched, chineseWeight(matched)))
            cursor += matched.length
        }

        // 2. Latin tokens and multi-word English technical phrases.
        val tokens = ArrayList<LatinToken>()
        englishTokenRegex.findAll(cleaned).forEach { match ->
            var token = match.value
            var end = match.range.last + 1
            while (token.isNotEmpty() && (token.endsWith('.') || token.endsWith('-'))) {
                token = token.dropLast(1)
                end -= 1
            }
            if (token.length < 2) return@forEach
            tokens.add(
                LatinToken(
                    raw = token,
                    lower = token.lowercase(Locale.ROOT),
                    normalized = normalizeEnglishKey(token),
                    start = match.range.first,
                    end = end,
                ),
            )
        }

        var tokenIndex = 0
        while (tokenIndex < tokens.size) {
            val first = tokens[tokenIndex]
            if (covered[first.start]) {
                tokenIndex += 1
                continue
            }
            var matchedCount = 0
            var matchedKey = ""
            var matchedDisplay = ""
            val maxCount = minOf(maxPhraseWords, tokens.size - tokenIndex)
            for (count in maxCount downTo 1) {
                var contiguous = true
                for (offset in 1 until count) {
                    val previous = tokens[tokenIndex + offset - 1]
                    val next = tokens[tokenIndex + offset]
                    if (!whitespaceOrHyphenRegex.matches(cleaned.substring(previous.end, next.start))) {
                        contiguous = false
                        break
                    }
                }
                if (!contiguous) continue
                val key = if (count == 1) {
                    first.normalized
                } else {
                    (0 until count).joinToString(" ") { tokens[tokenIndex + it].normalized }
                }
                val display = phraseDisplay[key] ?: continue
                matchedCount = count
                matchedKey = key
                matchedDisplay = display
                break
            }
            if (matchedCount > 0) {
                val last = tokens[tokenIndex + matchedCount - 1]
                for (position in first.start until minOf(last.end, covered.size)) covered[position] = true
                result.putIfAbsent(
                    matchedKey,
                    QuestionBankTerm(matchedKey, matchedDisplay, englishWeight(matchedKey)),
                )
                tokenIndex += matchedCount
            } else {
                tokenIndex += 1
            }
        }

        // 3. Remaining single English tokens.
        tokens.forEach { token ->
            if (covered[token.start]) return@forEach
            val key = token.lower
            if (key in englishStopWords) return@forEach
            if (key.all { it.isDigit() }) return@forEach
            val display = englishCanonical[key] ?: token.raw
            val weight = englishWeight(key)
            result.putIfAbsent(key, QuestionBankTerm(key = key, display = display, weight = weight))
        }

        // 4. Chinese bigrams outside matched technical vocabulary.
        hanRunRegex.findAll(cleaned).forEach { match ->
            val sequence = match.value
            if (sequence.length < 2) return@forEach
            val baseStart = match.range.first
            for (bigramIndex in 0 until sequence.length - 1) {
                val start = baseStart + bigramIndex
                if (covered[start] || covered[start + 1]) continue
                val bigram = sequence.substring(bigramIndex, bigramIndex + 2)
                if (bigram in chineseStopBigrams) continue
                if (bigram[0] in chineseStopChars && bigram[1] in chineseStopChars) continue
                result.putIfAbsent(bigram, QuestionBankTerm(key = bigram, display = bigram, weight = chineseWeight(bigram)))
            }
        }

        return result
    }

    private fun normalizeEnglishKey(value: String): String =
        whitespaceOrHyphenRegex.replace(value.trim().lowercase(Locale.ROOT), " ").trim()

    private fun englishWeight(key: String): Double = when {
        phraseDisplay.containsKey(key) -> 1.3
        englishCanonical.containsKey(key) -> 1.0
        else -> 0.55
    }

    private fun chineseWeight(term: String): Double = when {
        term !in chineseTermSet -> 0.35
        term.length <= 1 -> 0.9
        term.length == 2 -> 1.0
        term.length == 3 -> 1.1
        term.length == 4 -> 1.2
        else -> 1.3
    }
}

/**
 * Offline, deterministic resume + JD -> question bank recommender.
 *
 * Scoring is intentionally simple and explainable:
 * - A JD term hit weighs [JD_WEIGHT] (3.0) times the term weight.
 * - A Resume term hit weighs [RESUME_WEIGHT] (1.5) times the term weight.
 * - A term present in both JD and Resume and matching the question adds
 *   [ALIGNMENT_BONUS] (2.0) times the term weight, rewarding aligned requirements.
 * Category scores sum the scores of their matching questions; ties are broken deterministically.
 */
internal object QuestionBankRecommender {
    const val DEFAULT_MAX_CATEGORIES = 8
    const val DEFAULT_MAX_QUESTIONS = 20
    private const val JD_WEIGHT = 3.0
    private const val RESUME_WEIGHT = 1.5
    private const val ALIGNMENT_BONUS = 2.0

    fun recommend(
        resumeText: String,
        jdText: String,
        libraries: List<KnowledgeLibrary>,
        maxCategories: Int = DEFAULT_MAX_CATEGORIES,
        maxQuestions: Int = DEFAULT_MAX_QUESTIONS,
    ): QuestionBankRecommendation {
        val sources = libraries
            .filter { it.enabled }
            .flatMap { library ->
                library.documents.map { document ->
                    SourceDocument(
                        libraryId = library.id,
                        libraryName = library.name,
                        document = document,
                    )
                }
            }
        return recommendInternal(resumeText, jdText, sources, maxCategories, maxQuestions)
    }

    @JvmName("recommendDocuments")
    fun recommend(
        resumeText: String,
        jdText: String,
        documents: List<KnowledgeDocument>,
        maxCategories: Int = DEFAULT_MAX_CATEGORIES,
        maxQuestions: Int = DEFAULT_MAX_QUESTIONS,
    ): QuestionBankRecommendation = recommendInternal(
        resumeText = resumeText,
        jdText = jdText,
        sources = documents.map { document ->
            SourceDocument(libraryId = "", libraryName = "", document = document)
        },
        maxCategories = maxCategories,
        maxQuestions = maxQuestions,
    )

    fun recommendForDocuments(
        resumeText: String,
        jdText: String,
        documents: List<KnowledgeDocument>,
        maxCategories: Int = DEFAULT_MAX_CATEGORIES,
        maxQuestions: Int = DEFAULT_MAX_QUESTIONS,
    ): QuestionBankRecommendation = recommend(
        resumeText = resumeText,
        jdText = jdText,
        documents = documents,
        maxCategories = maxCategories,
        maxQuestions = maxQuestions,
    )

    fun extractTerms(text: String): List<String> =
        QuestionBankTermExtractor.extract(text).values
            .sortedWith(compareByDescending<QuestionBankTerm> { it.weight }.thenBy { it.display })
            .map { it.display }

    private data class SourceDocument(
        val libraryId: String,
        val libraryName: String,
        val document: KnowledgeDocument,
    )

    private data class BankEntry(
        val id: String,
        val libraryId: String,
        val libraryName: String,
        val documentId: String,
        val documentTitle: String,
        val title: String,
        val content: String,
        val locator: String,
        val attribution: String,
        val order: Int,
    )

    private data class MutableEntry(
        val id: String,
        var heading: String,
        var locator: String,
        var attribution: String,
        val text: StringBuilder,
    )

    private data class CategoryAccumulator(
        val key: String,
        val source: SourceDocument,
        var score: Double = 0.0,
        var matchedQuestionCount: Int = 0,
        val jdKeys: MutableSet<String> = LinkedHashSet(),
        val resumeKeys: MutableSet<String> = LinkedHashSet(),
    )

    private data class ScoredEntry(
        val question: RecommendedBankQuestion,
        val order: Int,
        val jdKeys: Set<String>,
        val resumeKeys: Set<String>,
    )

    private fun recommendInternal(
        resumeText: String,
        jdText: String,
        sources: List<SourceDocument>,
        maxCategories: Int,
        maxQuestions: Int,
    ): QuestionBankRecommendation {
        if (resumeText.isBlank() && jdText.isBlank()) {
            return QuestionBankRecommendation(state = QuestionBankRecommendationState.EMPTY_PROFILE)
        }
        val jdProfile = QuestionBankTermExtractor.extract(jdText)
        val resumeProfile = QuestionBankTermExtractor.extract(resumeText)
        if (jdProfile.isEmpty() && resumeProfile.isEmpty()) {
            return QuestionBankRecommendation(state = QuestionBankRecommendationState.NO_MATCH)
        }
        val entries = collectEntries(sources)
        if (entries.isEmpty()) {
            return QuestionBankRecommendation(state = QuestionBankRecommendationState.NO_MATCH)
        }

        val totalEntriesByDocument = entries.groupingBy { documentKey(it.libraryId, it.documentId) }.eachCount()
        val sourceByDocument = sources.associateBy { documentKey(it.libraryId, it.document.id) }
        val accumulators = LinkedHashMap<String, CategoryAccumulator>()
        val scoredEntries = ArrayList<ScoredEntry>()

        for (entry in entries) {
            val entryTerms = QuestionBankTermExtractor.extract(
                buildString {
                    append(entry.documentTitle).append('\n')
                    append(entry.title).append('\n')
                    append(entry.content).append('\n')
                    append(entry.locator)
                },
            )
            if (entryTerms.isEmpty()) continue
            val jdMatchedKeys = jdProfile.keys.filterTo(LinkedHashSet<String>()) { entryTerms.containsKey(it) }
            val resumeMatchedKeys = resumeProfile.keys.filterTo(LinkedHashSet<String>()) { entryTerms.containsKey(it) }
            if (jdMatchedKeys.isEmpty() && resumeMatchedKeys.isEmpty()) continue

            var score = 0.0
            jdMatchedKeys.forEach { key ->
                score += JD_WEIGHT * (jdProfile[key]?.weight ?: 1.0)
            }
            resumeMatchedKeys.forEach { key ->
                score += RESUME_WEIGHT * (resumeProfile[key]?.weight ?: 1.0)
            }
            jdMatchedKeys.forEach { key ->
                if (resumeMatchedKeys.contains(key)) {
                    val weight = jdProfile[key]?.weight ?: resumeProfile[key]?.weight ?: 1.0
                    score += ALIGNMENT_BONUS * weight
                }
            }
            if (score <= 0.0) continue

            val question = RecommendedBankQuestion(
                id = entry.id,
                libraryId = entry.libraryId,
                libraryName = entry.libraryName,
                documentId = entry.documentId,
                categoryTitle = entry.documentTitle,
                title = entry.title,
                questionPreview = buildQuestionPreview(entry),
                content = entry.content,
                score = score,
                matchedJdTerms = sortedTermDisplays(jdMatchedKeys, jdProfile),
                matchedResumeTerms = sortedTermDisplays(resumeMatchedKeys, resumeProfile),
                locator = entry.locator,
                attribution = entry.attribution,
            )
            scoredEntries.add(
                ScoredEntry(
                    question = question,
                    order = entry.order,
                    jdKeys = jdMatchedKeys,
                    resumeKeys = resumeMatchedKeys,
                ),
            )

            val key = documentKey(entry.libraryId, entry.documentId)
            val accumulator = accumulators.getOrPut(key) {
                CategoryAccumulator(
                    key = key,
                    source = sourceByDocument.getValue(key),
                )
            }
            accumulator.score += score
            accumulator.matchedQuestionCount += 1
            accumulator.jdKeys.addAll(jdMatchedKeys)
            accumulator.resumeKeys.addAll(resumeMatchedKeys)
        }

        if (scoredEntries.isEmpty()) {
            return QuestionBankRecommendation(
                state = QuestionBankRecommendationState.NO_MATCH,
                candidateQuestionCount = entries.size,
            )
        }

        val sortedEntries = scoredEntries.sortedWith(
            compareByDescending<ScoredEntry> { it.question.score }
                .thenByDescending { it.question.matchedJdTerms.size }
                .thenByDescending { it.question.matchedResumeTerms.size }
                .thenBy { it.question.libraryId }
                .thenBy { it.question.documentId }
                .thenBy { it.order }
                .thenBy { it.question.id },
        )
        val topEntries = sortedEntries.take(maxQuestions.coerceAtLeast(0))

        val categories = accumulators.values.mapNotNull { accumulator ->
            if (accumulator.score <= 0.0) return@mapNotNull null
            val document = accumulator.source.document
            RecommendedBankCategory(
                id = document.id,
                title = document.title.ifBlank { accumulator.source.libraryName },
                libraryId = accumulator.source.libraryId,
                libraryName = accumulator.source.libraryName,
                score = accumulator.score,
                matchedJdTerms = sortedTermDisplays(accumulator.jdKeys, jdProfile),
                matchedResumeTerms = sortedTermDisplays(accumulator.resumeKeys, resumeProfile),
                questionCount = totalEntriesByDocument[accumulator.key] ?: 0,
                matchedQuestionCount = accumulator.matchedQuestionCount,
            )
        }.sortedWith(
            compareByDescending<RecommendedBankCategory> { it.score }
                .thenByDescending { it.matchedJdTerms.size }
                .thenByDescending { it.matchedResumeTerms.size }
                .thenBy { it.title.lowercase(Locale.ROOT) }
                .thenBy { it.title }
                .thenBy { it.libraryId }
                .thenBy { it.id },
        ).take(maxCategories.coerceAtLeast(0))

        val matchedJdKeys = LinkedHashSet<String>()
        val matchedResumeKeys = LinkedHashSet<String>()
        scoredEntries.forEach { scored ->
            matchedJdKeys.addAll(scored.jdKeys)
            matchedResumeKeys.addAll(scored.resumeKeys)
        }

        return QuestionBankRecommendation(
            state = QuestionBankRecommendationState.OK,
            categories = categories,
            questions = topEntries.map { it.question },
            matchedJdTerms = sortedTermDisplays(matchedJdKeys, jdProfile),
            matchedResumeTerms = sortedTermDisplays(matchedResumeKeys, resumeProfile),
            candidateQuestionCount = entries.size,
        )
    }

    private fun documentKey(libraryId: String, documentId: String): String = "$libraryId\u0000$documentId"

    private fun sortedTermDisplays(
        keys: Set<String>,
        profile: Map<String, QuestionBankTerm>,
    ): List<String> = keys.mapNotNull { profile[it] }
        .sortedWith(
            compareByDescending<QuestionBankTerm> { it.weight }
                .thenBy { it.display.lowercase(Locale.ROOT) }
                .thenBy { it.display },
        )
        .map { it.display }
        .distinct()

    private fun buildQuestionPreview(entry: BankEntry): String = buildQuestionPreview(entry.content)

    private fun buildQuestionPreview(content: String): String {
        val lines = content.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val questionLine = lines.firstOrNull { it.startsWith("问题：") || it.startsWith("问题:") }
            ?.substringAfter("问题")
            ?.trimStart('：', ':', ' ')
            ?.trim()
            .orEmpty()
        val preview = questionLine.ifBlank {
            lines.firstOrNull { line ->
                !line.startsWith("答案：") &&
                    !line.startsWith("答案:") &&
                    !line.startsWith("要点") &&
                    !line.startsWith("追问") &&
                    !line.startsWith("参考")
            } ?: content
        }
        return preview.replace(Regex("\\s+"), " ").trim().take(200)
    }

    private fun collectEntries(sources: List<SourceDocument>): List<BankEntry> {
        val result = ArrayList<BankEntry>()
        var order = 0
        for (source in sources) {
            val document = source.document
            val chunks = document.chunks.sortedBy { it.chunkIndex }
            if (chunks.isEmpty()) continue
            val groups = LinkedHashMap<String, MutableEntry>()
            chunks.forEachIndexed { index, chunk ->
                val hasFragmentLocator = chunk.locator.contains("片段")
                val locatorBase = if (hasFragmentLocator) {
                    chunk.locator.substringBefore("片段").trim().trimEnd('·', ' ').trim()
                } else {
                    chunk.locator.trim()
                }
                val groupKey = if (hasFragmentLocator) {
                    "frag|$locatorBase|${chunk.heading}"
                } else {
                    "chunk|${chunk.id}|$index"
                }
                val existing = groups[groupKey]
                if (existing == null) {
                    groups[groupKey] = MutableEntry(
                        id = "${document.id}:${chunk.id}",
                        heading = chunk.heading,
                        locator = locatorBase,
                        attribution = chunk.attribution,
                        text = StringBuilder(chunk.text.trim()),
                    )
                } else {
                    if (existing.heading.isBlank() && chunk.heading.isNotBlank()) {
                        existing.heading = chunk.heading
                    }
                    if (existing.locator.isBlank() && locatorBase.isNotBlank()) {
                        existing.locator = locatorBase
                    }
                    if (existing.attribution.isBlank() && chunk.attribution.isNotBlank()) {
                        existing.attribution = chunk.attribution
                    }
                    val nextText = chunk.text.trim()
                    if (nextText.isNotEmpty()) {
                        if (existing.text.isNotEmpty()) existing.text.append('\n')
                        existing.text.append(nextText)
                    }
                }
            }
            groups.values.forEach { group ->
                val content = group.text.toString().trim()
                if (content.isBlank()) return@forEach
                val heading = group.heading.trim()
                val title = heading.ifBlank {
                    buildQuestionPreview(content).ifBlank { document.title }
                }
                result.add(
                    BankEntry(
                        id = group.id,
                        libraryId = source.libraryId,
                        libraryName = source.libraryName,
                        documentId = document.id,
                        documentTitle = document.title,
                        title = title,
                        content = content,
                        locator = group.locator,
                        attribution = group.attribution,
                        order = order,
                    ),
                )
                order += 1
            }
        }
        return result
    }
}
