package com.interviewassistant.android

import java.util.Locale
import kotlin.math.abs

internal enum class AsrCorrectionReason(val key: String) {
    VOCABULARY_CANONICAL("vocabulary_canonical"),
    VOCABULARY_CONFIRMED_ALIAS("vocabulary_confirmed_alias"),
    MIXED_HOTWORD("mixed_hotword"),
    CONTEXT_DISAMBIGUATION("context_disambiguation"),
}

internal data class AsrCorrectionSpan(
    val original: String,
    val replacement: String,
    val startIndex: Int,
    val endIndex: Int,
    val reason: AsrCorrectionReason,
    val evidence: List<String> = emptyList(),
)

internal data class AsrCorrectionResult(
    val rawText: String,
    val correctedText: String,
    val spans: List<AsrCorrectionSpan> = emptyList(),
) {
    val hasChanges: Boolean get() = spans.isNotEmpty() && correctedText != rawText
}

/**
 * Local, deterministic mixed-language hotword enhancer and context-aware ASR corrector (ASR-01 / ASR-03).
 *
 * Guarantees:
 * - Always preserves [rawText] verbatim in [AsrCorrectionResult.rawText].
 * - Never calls LLMs or paid APIs, and never mutates model state.
 * - Respects disabled built-in terms and never uses unconfirmed candidates.
 * - Strictly gates homophones and ambiguous Chinese/English confusions by technical cues and context.
 */
internal object AsrContextCorrector {
    private val sentenceDelimiters = charArrayOf('。', '.', '!', '?', '！', '？', ';', '；', '\n')

    private val sentenceTechnicalCue = Regex(
        "(?i)(?<![A-Za-z0-9_])(" +
            "数据库|数据表|表结构|分区|分表|分库|建表|表空间|存储过程|触发器|视图|执行计划|联合索引|聚集索引|回表|死锁|读写分离|主备|" +
            "索引|慢查询|查询|事务|隔离级别|锁机制|主从|分库分表|持久层|持久化|缓存|穿透|击穿|雪崩|淘汰策略|" +
            "微服务|分布式|高并发|并发|多线程|线程池|协程|异步|挂起|调度|回调|消息队列|消费组|注册中心|配置中心|网关|熔断|限流|负载均衡|" +
            "容器|集群|镜像|调度|编排|部署|节点|接口|协议|握手|序列化|反序列化|鉴权|令牌|源码|注解|依赖注入|编译器|" +
            "内存安全|内存泄漏|所有权|垃圾回收|虚拟机|架构|框架|组件|后端|前端|移动端|客户端|服务端|排查|报错|性能|优化|延迟|吞吐|" +
            "向量|大模型|微调|推理|分词|召回|重排|检索|链路|引擎|管道|日志|监控|压测|容灾|高可用|扩容|降级|智能体|语音识别|转写|热词|词库|区别|差异|不同|对比|原理|底层|实现|问题|设计|方案|" +
            "database|partition|sharding|replica|table|schema|query|index|transaction|cache|concurrency|coroutine|goroutine|microservice|cluster|container|" +
            "framework|compiler|memory|orm|dao|crud|api|sdk|jvm|k8s|sql|http|https|grpc|json|protobuf|backend|frontend|android|kotlin|java|redis|mysql|jwt|spring|oracle|postgresql|postgres" +
            ")(?![A-Za-z0-9_])",
    )

    private val databaseContextCue = Regex(
        "(?i)(?<![A-Za-z0-9_])(" +
            "数据库|数据表|表结构|分区|分表|分库|建表|表空间|索引|慢查询|查询|事务|隔离级别|锁机制|主从|分库分表|存储过程|执行计划|联合索引|聚集索引|回表|死锁|读写分离|主备|持久层|mvcc|wal|" +
            "database|partition|sharding|table|schema|query|index|transaction|sql|mysql|oracle|postgresql|postgres|pgvector|innodb|binlog" +
            ")(?![A-Za-z0-9_])",
    )

    private val travelNegativeCue = Regex("机票|酒店|旅游|出行|携程网|订票|度假|景点|火车票")
    private val nonTechNameOrMediaNegativeCue = Regex(
        "(?i)(?<![A-Za-z0-9_])(?:movie|film|book|novel|whiteboard|drawing|draw|photo|picture|friends|pg-?13|p&g|mr\\.|mrs\\.|ms\\.|dr\\.|park|stadium|hotel|restaurant)(?![A-Za-z0-9_])|电影|续集|小说|朋友圈|画一个|画圆|照片|餐厅|公园",
    )

    private val coroutineContextCue = Regex(
        "(?i)(?<![A-Za-z0-9_])(?:kotlin|android|coroutine|coroutines|suspend|flow|stateflow|async|并发|异步|线程|挂起|调度|协程|主线程|io线程)(?![A-Za-z0-9_])",
    )

    private val dockerContextCue = Regex(
        "(?i)(?<![A-Za-z0-9_])(?:docker|容器|镜像|kubernetes|k8s|部署|编排|dockerfile|pod|集群)(?![A-Za-z0-9_])",
    )

    private val legacyStrictProximityCue = Regex(
        "(?i)(?<![A-Za-z0-9_])(?:redis|jwt|spring[ -]?boot|sql|database|数据库|查询|区别|差异|不同|对比|索引|缓存|事务|排查|架构|问题)(?![A-Za-z0-9_])",
    )

    private data class MixedRule(
        val pattern: Regex,
        val canonical: String,
        val domainHintPattern: Regex,
        val reason: AsrCorrectionReason,
        val requireBothDomainAndNearbyCue: Boolean = false,
        val requireDomainAndSentenceCue: Regex? = null,
        val requireContextCue: Regex? = null,
        val negativeSentenceCue: Regex? = null,
        val allowWithoutContextIfTechCueInSentence: Boolean = false,
    )

    private val mixedRules: List<MixedRule> = listOf(
        // Strict legacy English homophones (must keep negative tests safe!)
        MixedRule(
            pattern = boundaryRegex("my[ -]+circlecle|my[ -]+circle|my[ -]+sequel|my[ -]+sql"),
            canonical = "MySQL",
            domainHintPattern = boundaryRegex("mysql"),
            reason = AsrCorrectionReason.MIXED_HOTWORD,
            requireBothDomainAndNearbyCue = true,
        ),
        MixedRule(
            pattern = boundaryRegex("radis|read[ -]?this"),
            canonical = "Redis",
            domainHintPattern = boundaryRegex("redis"),
            reason = AsrCorrectionReason.MIXED_HOTWORD,
            requireBothDomainAndNearbyCue = true,
        ),
        MixedRule(
            pattern = boundaryRegex("spring[ -]?bot|springboot|spring[ -]?boot"),
            canonical = "Spring Boot",
            domainHintPattern = boundaryRegex("spring[ -]?boot"),
            reason = AsrCorrectionReason.MIXED_HOTWORD,
            requireBothDomainAndNearbyCue = true,
        ),
        // High-precision Chinese transliterations & mixed-language ASR errors
        MixedRule(
            pattern = Regex("麦斯扣|迈思扣|买思扣"),
            canonical = "MySQL",
            domainHintPattern = boundaryRegex("mysql|数据库|innodb"),
            reason = AsrCorrectionReason.MIXED_HOTWORD,
            allowWithoutContextIfTechCueInSentence = true,
        ),
        MixedRule(
            pattern = Regex("瑞迪斯|雷迪斯|瑞第斯"),
            canonical = "Redis",
            domainHintPattern = boundaryRegex("redis|缓存"),
            reason = AsrCorrectionReason.MIXED_HOTWORD,
            allowWithoutContextIfTechCueInSentence = true,
        ),
        MixedRule(
            pattern = Regex("库伯尼提斯|酷伯尼提斯|(?<![A-Za-z0-9_])k\\s*(?:eight|8)\\s*s(?![A-Za-z0-9_])", RegexOption.IGNORE_CASE),
            canonical = "Kubernetes",
            domainHintPattern = boundaryRegex("kubernetes|k8s|容器|集群"),
            reason = AsrCorrectionReason.MIXED_HOTWORD,
            allowWithoutContextIfTechCueInSentence = true,
        ),
        MixedRule(
            pattern = Regex("卡夫卡"),
            canonical = "Kafka",
            domainHintPattern = boundaryRegex("kafka|消息队列|消费组|broker"),
            reason = AsrCorrectionReason.CONTEXT_DISAMBIGUATION,
            allowWithoutContextIfTechCueInSentence = true,
        ),
        MixedRule(
            pattern = Regex("恩金克斯|安金克斯"),
            canonical = "Nginx",
            domainHintPattern = boundaryRegex("nginx|网关|反向代理|负载均衡"),
            reason = AsrCorrectionReason.MIXED_HOTWORD,
            allowWithoutContextIfTechCueInSentence = true,
        ),
        MixedRule(
            pattern = Regex("麦巴提斯"),
            canonical = "MyBatis",
            domainHintPattern = boundaryRegex("mybatis|持久层|orm"),
            reason = AsrCorrectionReason.MIXED_HOTWORD,
            allowWithoutContextIfTechCueInSentence = true,
        ),
        MixedRule(
            pattern = Regex("内蒂"),
            canonical = "Netty",
            domainHintPattern = boundaryRegex("netty|nio|网络框架"),
            reason = AsrCorrectionReason.CONTEXT_DISAMBIGUATION,
            allowWithoutContextIfTechCueInSentence = true,
        ),
        MixedRule(
            pattern = Regex("达博"),
            canonical = "Dubbo",
            domainHintPattern = boundaryRegex("dubbo|rpc|微服务"),
            reason = AsrCorrectionReason.CONTEXT_DISAMBIGUATION,
            allowWithoutContextIfTechCueInSentence = true,
        ),
        MixedRule(
            pattern = Regex("纳科斯"),
            canonical = "Nacos",
            domainHintPattern = boundaryRegex("nacos|注册中心|配置中心"),
            reason = AsrCorrectionReason.MIXED_HOTWORD,
            allowWithoutContextIfTechCueInSentence = true,
        ),
        MixedRule(
            pattern = Regex("米尔维斯"),
            canonical = "Milvus",
            domainHintPattern = boundaryRegex("milvus|向量|rag"),
            reason = AsrCorrectionReason.MIXED_HOTWORD,
            allowWithoutContextIfTechCueInSentence = true,
        ),
        MixedRule(
            pattern = Regex("浪链"),
            canonical = "LangChain",
            domainHintPattern = boundaryRegex("langchain|rag|llm|agent"),
            reason = AsrCorrectionReason.MIXED_HOTWORD,
            allowWithoutContextIfTechCueInSentence = true,
        ),
        MixedRule(
            pattern = Regex("派托奇|(?<![A-Za-z0-9_])py[ -]+torch(?![A-Za-z0-9_])", RegexOption.IGNORE_CASE),
            canonical = "PyTorch",
            domainHintPattern = boundaryRegex("pytorch|大模型|微调|推理"),
            reason = AsrCorrectionReason.MIXED_HOTWORD,
            allowWithoutContextIfTechCueInSentence = true,
        ),
        MixedRule(
            pattern = Regex("克里克豪斯|(?<![A-Za-z0-9_])click[ -]+house(?![A-Za-z0-9_])", RegexOption.IGNORE_CASE),
            canonical = "ClickHouse",
            domainHintPattern = boundaryRegex("clickhouse|olap|数据库"),
            reason = AsrCorrectionReason.MIXED_HOTWORD,
            allowWithoutContextIfTechCueInSentence = true,
        ),
        MixedRule(
            pattern = Regex(
                "波斯特格雷斯|(?<![A-Za-z0-9_])(?:post[ -]+gres(?:ql)?|post[ -]+gress|postgre[ -]+sql|post[ -]+sql|post[ -]+sequel|post[ -]+circle(?:cle)?|pg[ -]+sql|pg[ -]+sequel|pg[ -]+circle)(?![A-Za-z0-9_])",
                RegexOption.IGNORE_CASE,
            ),
            canonical = "PostgreSQL",
            domainHintPattern = boundaryRegex("postgresql|postgres|pgvector|pgsql"),
            reason = AsrCorrectionReason.MIXED_HOTWORD,
            requireContextCue = databaseContextCue,
            negativeSentenceCue = nonTechNameOrMediaNegativeCue,
        ),
        // Context-strict database ASR misrecognitions (NEVER globally forced without domain context):
        // e.g. "circlecle数据库..." -> Oracle ONLY when Oracle is grounded in context/vocab + DB cue in sentence.
        MixedRule(
            pattern = Regex("(?i)(?<![A-Za-z0-9_])(?<!my )(?<!my-)circlecle(?![A-Za-z0-9_])"),
            canonical = "Oracle",
            domainHintPattern = boundaryRegex("oracle|pl/sql|甲骨文"),
            reason = AsrCorrectionReason.CONTEXT_DISAMBIGUATION,
            requireDomainAndSentenceCue = databaseContextCue,
            negativeSentenceCue = nonTechNameOrMediaNegativeCue,
        ),
        // High-precision Oracle phonetic/spaced misspellings strictly gated by database context.
        MixedRule(
            pattern = Regex("奥拉科|奥拉克尔|(?<![A-Za-z0-9_])(?:ora[ -]+cle|oricle|oracal|oracl|oracel)(?![A-Za-z0-9_])", RegexOption.IGNORE_CASE),
            canonical = "Oracle",
            domainHintPattern = boundaryRegex("oracle|pl/sql|数据库"),
            reason = AsrCorrectionReason.MIXED_HOTWORD,
            requireContextCue = databaseContextCue,
            negativeSentenceCue = nonTechNameOrMediaNegativeCue,
        ),
        // e.g. "在PGCl上使用分区的功能吗" -> PostgreSQL ONLY when PostgreSQL/PGSQL is grounded in context/vocab + DB cue.
        MixedRule(
            pattern = boundaryRegex("pg[ -]?cl"),
            canonical = "PostgreSQL",
            domainHintPattern = boundaryRegex("postgresql|postgres|pgsql"),
            reason = AsrCorrectionReason.CONTEXT_DISAMBIGUATION,
            requireDomainAndSentenceCue = databaseContextCue,
            negativeSentenceCue = nonTechNameOrMediaNegativeCue,
        ),
        MixedRule(
            pattern = boundaryRegex("pg[ -]+vector"),
            canonical = "pgvector",
            domainHintPattern = boundaryRegex("pgvector|postgresql|向量"),
            reason = AsrCorrectionReason.MIXED_HOTWORD,
            allowWithoutContextIfTechCueInSentence = true,
        ),
        MixedRule(
            pattern = boundaryRegex("spring[ -]+m[ -]?v[ -]?c"),
            canonical = "Spring MVC",
            domainHintPattern = boundaryRegex("spring[ -]?mvc|spring|微服务|后端"),
            reason = AsrCorrectionReason.MIXED_HOTWORD,
            allowWithoutContextIfTechCueInSentence = true,
        ),
        MixedRule(
            pattern = boundaryRegex("kuber[ -]+netes"),
            canonical = "Kubernetes",
            domainHintPattern = boundaryRegex("kubernetes|k8s|容器|集群"),
            reason = AsrCorrectionReason.MIXED_HOTWORD,
            allowWithoutContextIfTechCueInSentence = true,
        ),
        MixedRule(
            pattern = boundaryRegex("docker[ -]+file"),
            canonical = "Dockerfile",
            domainHintPattern = boundaryRegex("dockerfile|docker|容器|镜像"),
            reason = AsrCorrectionReason.MIXED_HOTWORD,
            allowWithoutContextIfTechCueInSentence = true,
        ),
        MixedRule(
            pattern = boundaryRegex("fast[ -]+api"),
            canonical = "FastAPI",
            domainHintPattern = boundaryRegex("fastapi|python|api|接口"),
            reason = AsrCorrectionReason.MIXED_HOTWORD,
            allowWithoutContextIfTechCueInSentence = true,
        ),
        MixedRule(
            pattern = boundaryRegex("open[ -]+ai"),
            canonical = "OpenAI",
            domainHintPattern = boundaryRegex("openai|llm|大模型|gpt"),
            reason = AsrCorrectionReason.MIXED_HOTWORD,
            allowWithoutContextIfTechCueInSentence = true,
        ),
        MixedRule(
            pattern = Regex("芒果\\s*db|蒙戈\\s*db|(?<![A-Za-z0-9_])mongo[ -]+db(?![A-Za-z0-9_])", RegexOption.IGNORE_CASE),
            canonical = "MongoDB",
            domainHintPattern = boundaryRegex("mongodb|nosql|数据库"),
            reason = AsrCorrectionReason.MIXED_HOTWORD,
            allowWithoutContextIfTechCueInSentence = true,
        ),
        MixedRule(
            pattern = Regex("兔子\\s*mq|(?<![A-Za-z0-9_])rabbit[ -]+mq(?![A-Za-z0-9_])", RegexOption.IGNORE_CASE),
            canonical = "RabbitMQ",
            domainHintPattern = boundaryRegex("rabbitmq|消息队列|mq"),
            reason = AsrCorrectionReason.MIXED_HOTWORD,
            allowWithoutContextIfTechCueInSentence = true,
        ),
        MixedRule(
            pattern = Regex("火箭\\s*mq|(?<![A-Za-z0-9_])rocket[ -]+mq(?![A-Za-z0-9_])", RegexOption.IGNORE_CASE),
            canonical = "RocketMQ",
            domainHintPattern = boundaryRegex("rocketmq|消息队列|mq"),
            reason = AsrCorrectionReason.MIXED_HOTWORD,
            allowWithoutContextIfTechCueInSentence = true,
        ),
        MixedRule(
            pattern = boundaryRegex("spring[ -]?cloud|springcloud"),
            canonical = "Spring Cloud",
            domainHintPattern = boundaryRegex("spring[ -]?cloud|微服务"),
            reason = AsrCorrectionReason.MIXED_HOTWORD,
            allowWithoutContextIfTechCueInSentence = true,
        ),
        MixedRule(
            pattern = boundaryRegex("elastic[ -]+search"),
            canonical = "Elasticsearch",
            domainHintPattern = boundaryRegex("elasticsearch|es|索引|检索"),
            reason = AsrCorrectionReason.MIXED_HOTWORD,
            allowWithoutContextIfTechCueInSentence = true,
        ),
        MixedRule(
            pattern = boundaryRegex("zoo[ -]+keeper"),
            canonical = "ZooKeeper",
            domainHintPattern = boundaryRegex("zookeeper|分布式|注册中心"),
            reason = AsrCorrectionReason.MIXED_HOTWORD,
            allowWithoutContextIfTechCueInSentence = true,
        ),
        MixedRule(
            pattern = boundaryRegex("proto[ -]+buff?"),
            canonical = "Protobuf",
            domainHintPattern = boundaryRegex("protobuf|grpc|序列化"),
            reason = AsrCorrectionReason.MIXED_HOTWORD,
            allowWithoutContextIfTechCueInSentence = true,
        ),
        MixedRule(
            pattern = boundaryRegex("web[ -]+socket"),
            canonical = "WebSocket",
            domainHintPattern = boundaryRegex("websocket|协议|长连接"),
            reason = AsrCorrectionReason.MIXED_HOTWORD,
            allowWithoutContextIfTechCueInSentence = true,
        ),
        MixedRule(
            pattern = boundaryRegex("graph[ -]+q\\s*l"),
            canonical = "GraphQL",
            domainHintPattern = boundaryRegex("graphql|api|接口"),
            reason = AsrCorrectionReason.MIXED_HOTWORD,
            allowWithoutContextIfTechCueInSentence = true,
        ),
        MixedRule(
            pattern = boundaryRegex("g[ -]+r\\s*p\\s*c"),
            canonical = "gRPC",
            domainHintPattern = boundaryRegex("grpc|rpc|微服务"),
            reason = AsrCorrectionReason.MIXED_HOTWORD,
            allowWithoutContextIfTechCueInSentence = true,
        ),
        MixedRule(
            pattern = boundaryRegex("o[ -]+auth"),
            canonical = "OAuth",
            domainHintPattern = boundaryRegex("oauth|鉴权|令牌"),
            reason = AsrCorrectionReason.MIXED_HOTWORD,
            allowWithoutContextIfTechCueInSentence = true,
        ),
        MixedRule(
            pattern = boundaryRegex("rest[ -]+full?"),
            canonical = "RESTful",
            domainHintPattern = boundaryRegex("restful|rest|api|接口"),
            reason = AsrCorrectionReason.MIXED_HOTWORD,
            allowWithoutContextIfTechCueInSentence = true,
        ),
        MixedRule(
            pattern = boundaryRegex("type[ -]+script"),
            canonical = "TypeScript",
            domainHintPattern = boundaryRegex("typescript|前端|react|vue"),
            reason = AsrCorrectionReason.MIXED_HOTWORD,
            allowWithoutContextIfTechCueInSentence = true,
        ),
        MixedRule(
            pattern = boundaryRegex("java[ -]+script"),
            canonical = "JavaScript",
            domainHintPattern = boundaryRegex("javascript|前端|node"),
            reason = AsrCorrectionReason.MIXED_HOTWORD,
            allowWithoutContextIfTechCueInSentence = true,
        ),
        MixedRule(
            pattern = boundaryRegex("next[ -]+js"),
            canonical = "Next.js",
            domainHintPattern = boundaryRegex("next\\.js|react|前端"),
            reason = AsrCorrectionReason.MIXED_HOTWORD,
            allowWithoutContextIfTechCueInSentence = true,
        ),
        MixedRule(
            pattern = boundaryRegex("node[ -]+js"),
            canonical = "Node.js",
            domainHintPattern = boundaryRegex("node\\.js|后端|前端"),
            reason = AsrCorrectionReason.MIXED_HOTWORD,
            allowWithoutContextIfTechCueInSentence = true,
        ),
        MixedRule(
            pattern = boundaryRegex("vue[ -]+js"),
            canonical = "Vue.js",
            domainHintPattern = boundaryRegex("vue\\.js|vue|前端"),
            reason = AsrCorrectionReason.MIXED_HOTWORD,
            allowWithoutContextIfTechCueInSentence = true,
        ),
        MixedRule(
            pattern = boundaryRegex("inno[ -]+db"),
            canonical = "InnoDB",
            domainHintPattern = boundaryRegex("innodb|mysql|索引|事务"),
            reason = AsrCorrectionReason.MIXED_HOTWORD,
            allowWithoutContextIfTechCueInSentence = true,
        ),
        MixedRule(
            pattern = boundaryRegex("bin[ -]+log"),
            canonical = "Binlog",
            domainHintPattern = boundaryRegex("binlog|mysql|主从|日志"),
            reason = AsrCorrectionReason.MIXED_HOTWORD,
            allowWithoutContextIfTechCueInSentence = true,
        ),
        MixedRule(
            pattern = boundaryRegex("redo[ -]+log"),
            canonical = "Redo Log",
            domainHintPattern = boundaryRegex("redo|innodb|mysql|事务"),
            reason = AsrCorrectionReason.MIXED_HOTWORD,
            allowWithoutContextIfTechCueInSentence = true,
        ),
        MixedRule(
            pattern = boundaryRegex("undo[ -]+log"),
            canonical = "Undo Log",
            domainHintPattern = boundaryRegex("undo|mvcc|innodb|mysql|事务"),
            reason = AsrCorrectionReason.MIXED_HOTWORD,
            allowWithoutContextIfTechCueInSentence = true,
        ),
        MixedRule(
            pattern = Regex("(?<![A-Za-z0-9_])b(?:加|\\s+plus\\s+)(?:树|tree)(?![A-Za-z0-9_])", RegexOption.IGNORE_CASE),
            canonical = "B+树",
            domainHintPattern = boundaryRegex("mysql|innodb|索引|b\\+树"),
            reason = AsrCorrectionReason.MIXED_HOTWORD,
            allowWithoutContextIfTechCueInSentence = true,
        ),
        MixedRule(
            pattern = Regex("(?<![A-Za-z0-9_])c(?:加加|\\s+plus\\s+plus)(?![A-Za-z0-9_])", RegexOption.IGNORE_CASE),
            canonical = "C++",
            domainHintPattern = boundaryRegex("c\\+\\+|cpp|编译器|内存"),
            reason = AsrCorrectionReason.MIXED_HOTWORD,
            allowWithoutContextIfTechCueInSentence = true,
        ),
        MixedRule(
            pattern = boundaryRegex("c\\s+i\\s+c\\s+d|ci\\s+cd"),
            canonical = "CI/CD",
            domainHintPattern = boundaryRegex("ci/cd|docker|部署|流水线"),
            reason = AsrCorrectionReason.MIXED_HOTWORD,
            allowWithoutContextIfTechCueInSentence = true,
        ),
        MixedRule(
            pattern = boundaryRegex("j\\s+u\\s+c"),
            canonical = "JUC",
            domainHintPattern = boundaryRegex("juc|java|并发|锁|线程池"),
            reason = AsrCorrectionReason.MIXED_HOTWORD,
            allowWithoutContextIfTechCueInSentence = true,
        ),
        MixedRule(
            pattern = boundaryRegex("m\\s+v\\s+c\\s+c"),
            canonical = "MVCC",
            domainHintPattern = boundaryRegex("mvcc|mysql|事务|隔离级别"),
            reason = AsrCorrectionReason.MIXED_HOTWORD,
            allowWithoutContextIfTechCueInSentence = true,
        ),
        MixedRule(
            pattern = boundaryRegex("a\\s+q\\s+s"),
            canonical = "AQS",
            domainHintPattern = boundaryRegex("aqs|java|juc|锁"),
            reason = AsrCorrectionReason.MIXED_HOTWORD,
            allowWithoutContextIfTechCueInSentence = true,
        ),
        MixedRule(
            pattern = boundaryRegex("j\\s+v\\s+m"),
            canonical = "JVM",
            domainHintPattern = boundaryRegex("jvm|java|gc|垃圾回收|内存"),
            reason = AsrCorrectionReason.MIXED_HOTWORD,
            allowWithoutContextIfTechCueInSentence = true,
        ),
        MixedRule(
            pattern = boundaryRegex("q\\s+p\\s+s"),
            canonical = "QPS",
            domainHintPattern = boundaryRegex("qps|并发|吞吐|压测|延迟"),
            reason = AsrCorrectionReason.MIXED_HOTWORD,
            allowWithoutContextIfTechCueInSentence = true,
        ),
        MixedRule(
            pattern = boundaryRegex("o\\s+o\\s+m"),
            canonical = "OOM",
            domainHintPattern = boundaryRegex("oom|jvm|内存|排查"),
            reason = AsrCorrectionReason.MIXED_HOTWORD,
            allowWithoutContextIfTechCueInSentence = true,
        ),
        MixedRule(
            pattern = boundaryRegex("a\\s+n\\s+r"),
            canonical = "ANR",
            domainHintPattern = boundaryRegex("anr|android|主线程|卡顿"),
            reason = AsrCorrectionReason.MIXED_HOTWORD,
            allowWithoutContextIfTechCueInSentence = true,
        ),
        MixedRule(
            pattern = boundaryRegex("sense[ -]+voice"),
            canonical = "SenseVoice",
            domainHintPattern = boundaryRegex("sensevoice|asr|语音识别|onnx"),
            reason = AsrCorrectionReason.MIXED_HOTWORD,
            allowWithoutContextIfTechCueInSentence = true,
        ),
        MixedRule(
            pattern = boundaryRegex("deep[ -]+seek"),
            canonical = "DeepSeek",
            domainHintPattern = boundaryRegex("deepseek|大模型|llm"),
            reason = AsrCorrectionReason.MIXED_HOTWORD,
            allowWithoutContextIfTechCueInSentence = true,
        ),
        // Context-disambiguated Chinese homophones
        MixedRule(
            pattern = Regex("携程"),
            canonical = "协程",
            domainHintPattern = coroutineContextCue,
            reason = AsrCorrectionReason.CONTEXT_DISAMBIGUATION,
            requireContextCue = coroutineContextCue,
            negativeSentenceCue = travelNegativeCue,
        ),
        MixedRule(
            pattern = Regex("刀客"),
            canonical = "Docker",
            domainHintPattern = dockerContextCue,
            reason = AsrCorrectionReason.CONTEXT_DISAMBIGUATION,
            requireContextCue = dockerContextCue,
        ),
    )

    private val legacyCaseFixes = listOf(
        boundaryRegex("mysql") to "MySQL",
        boundaryRegex("redis") to "Redis",
        boundaryRegex("jwt") to "JWT",
    )

    private data class ReplacementCandidate(
        val startIndex: Int,
        val endIndex: Int,
        val original: String,
        val replacement: String,
        val reason: AsrCorrectionReason,
        val evidence: List<String>,
    )

    fun correct(
        rawText: String,
        contextHints: String = "",
        recentConversationContext: String = "",
        vocabularyEntries: List<TechnicalVocabularyEntry> = emptyList(),
    ): AsrCorrectionResult {
        if (rawText.isEmpty()) return AsrCorrectionResult(rawText = rawText, correctedText = rawText)

        val combinedContext = listOf(contextHints, recentConversationContext)
            .filter(String::isNotBlank)
            .joinToString("\n")
        val disabledKeys = vocabularyEntries
            .filter { it.isDisabled }
            .map { TechnicalVocabularyValidator.canonicalKey(it.term) }
            .toHashSet()
        val activeEntries = vocabularyEntries.filter { it.isActive }

        // Pass 1: Official conservative TechnicalVocabularyMatcher (canonical casing + user-confirmed aliases)
        val vocabResult = TechnicalVocabularyMatcher.suggestCorrection(
            text = rawText,
            entries = activeEntries,
            contextHints = combinedContext,
        )
        val workingText = vocabResult.suggestedText
        val spans = vocabResult.matches.map { match ->
            AsrCorrectionSpan(
                original = match.originalSpan,
                replacement = match.replacement,
                startIndex = match.startIndex,
                endIndex = match.endIndex,
                reason = if (match.basis == TechnicalVocabularyMatchBasis.CANONICAL_CASE_NORMALIZATION) {
                    AsrCorrectionReason.VOCABULARY_CANONICAL
                } else {
                    AsrCorrectionReason.VOCABULARY_CONFIRMED_ALIAS
                },
                evidence = match.contextEvidence,
            )
        }.toMutableList()

        // Pass 2: Mixed-language hotwords + context disambiguation + spaced active vocabulary compounds
        val dynamicSpacedRules = buildDynamicSpacedCompoundRules(activeEntries)
        val candidates = ArrayList<ReplacementCandidate>()

        for (rule in mixedRules) {
            if (TechnicalVocabularyValidator.canonicalKey(rule.canonical) in disabledKeys) continue
            collectCandidatesForRule(workingText, rule, combinedContext, candidates)
        }
        for (rule in dynamicSpacedRules) {
            if (TechnicalVocabularyValidator.canonicalKey(rule.canonical) in disabledKeys) continue
            collectCandidatesForRule(workingText, rule, combinedContext, candidates)
        }
        for ((pattern, canonical) in legacyCaseFixes) {
            if (TechnicalVocabularyValidator.canonicalKey(canonical) in disabledKeys) continue
            for (match in pattern.findAll(workingText)) {
                if (match.value == canonical) continue
                val start = match.range.first
                val end = match.range.last + 1
                if (TechnicalVocabularyMatcher.isInsideCodeOrIdentifier(workingText, start, end)) {
                    continue
                }
                candidates.add(
                    ReplacementCandidate(
                        startIndex = start,
                        endIndex = end,
                        original = match.value,
                        replacement = canonical,
                        reason = AsrCorrectionReason.MIXED_HOTWORD,
                        evidence = emptyList(),
                    ),
                )
            }
        }

        if (candidates.isEmpty()) {
            return AsrCorrectionResult(
                rawText = rawText,
                correctedText = workingText,
                spans = spans,
            )
        }

        candidates.sortWith(
            compareByDescending<ReplacementCandidate> { it.endIndex - it.startIndex }
                .thenBy { it.startIndex },
        )
        val occupied = BooleanArray(workingText.length)
        val accepted = ArrayList<ReplacementCandidate>()
        for (candidate in candidates) {
            var overlaps = false
            for (i in candidate.startIndex until candidate.endIndex) {
                if (occupied[i]) {
                    overlaps = true
                    break
                }
            }
            if (overlaps) continue
            for (i in candidate.startIndex until candidate.endIndex) {
                occupied[i] = true
            }
            if (candidate.original != candidate.replacement) {
                accepted.add(candidate)
            }
        }

        if (accepted.isEmpty()) {
            return AsrCorrectionResult(
                rawText = rawText,
                correctedText = workingText,
                spans = spans,
            )
        }

        accepted.sortBy { it.startIndex }
        val builder = StringBuilder(workingText.length + 16)
        var cursor = 0
        for (item in accepted) {
            builder.append(workingText, cursor, item.startIndex)
            builder.append(item.replacement)
            cursor = item.endIndex
            spans.add(
                AsrCorrectionSpan(
                    original = item.original,
                    replacement = item.replacement,
                    startIndex = item.startIndex,
                    endIndex = item.endIndex,
                    reason = item.reason,
                    evidence = item.evidence,
                ),
            )
        }
        builder.append(workingText, cursor, workingText.length)

        return AsrCorrectionResult(
            rawText = rawText,
            correctedText = builder.toString(),
            spans = spans.sortedBy { it.startIndex },
        )
    }

    private fun collectCandidatesForRule(
        text: String,
        rule: MixedRule,
        combinedContext: String,
        out: MutableList<ReplacementCandidate>,
    ) {
        for (match in rule.pattern.findAll(text)) {
            if (match.value == rule.canonical) continue
            val start = match.range.first
            val end = match.range.last + 1
            val (sentenceStart, sentenceEnd) = findSentenceBounds(text, start, end)
            val sentence = text.substring(sentenceStart, sentenceEnd)
            val localStart = start - sentenceStart
            val localEnd = end - sentenceStart
            val sentenceWithoutTarget = sentence.substring(0, localStart) + " " + sentence.substring(localEnd)

            // Never rewrite inside code spans, dot-access, paths, snake/kebab identifiers, or function calls.
            if (TechnicalVocabularyMatcher.isInsideCodeOrIdentifier(text, start, end)) {
                continue
            }

            if (rule.negativeSentenceCue != null && rule.negativeSentenceCue.containsMatchIn(sentence)) {
                continue
            }

            // Guard English-only prose preceded by ordinary determiners (e.g. "a post circle", "the sequel")
            if (hasDeterminerBeforeInPureEnglish(sentence, localStart)) {
                continue
            }

            if (rule.requireDomainAndSentenceCue != null) {
                val hasDomain = combinedContext.isNotBlank() && rule.domainHintPattern.containsMatchIn(combinedContext)
                if (!hasDomain) continue
                val hasCueInSentence = rule.requireDomainAndSentenceCue.containsMatchIn(sentenceWithoutTarget)
                if (!hasCueInSentence) continue
                out.add(
                    ReplacementCandidate(
                        startIndex = start,
                        endIndex = end,
                        original = match.value,
                        replacement = rule.canonical,
                        reason = rule.reason,
                        evidence = listOf("context:${rule.canonical}", "sentence_domain_cue"),
                    ),
                )
                continue
            }

            if (rule.requireBothDomainAndNearbyCue) {
                val hasDomain = combinedContext.isNotBlank() && rule.domainHintPattern.containsMatchIn(combinedContext)
                if (!hasDomain) continue
                val hasNearbyCue = legacyStrictProximityCue.findAll(sentence).any { cue ->
                    val cueStart = sentenceStart + cue.range.first
                    val cueEnd = sentenceStart + cue.range.last
                    (cueEnd < start || cueStart > match.range.last) &&
                        minOf(abs(start - cueEnd), abs(cueStart - match.range.last)) <= 28
                }
                if (!hasNearbyCue) continue
                out.add(
                    ReplacementCandidate(
                        startIndex = start,
                        endIndex = end,
                        original = match.value,
                        replacement = rule.canonical,
                        reason = rule.reason,
                        evidence = listOf("context:${rule.canonical}"),
                    ),
                )
                continue
            }

            if (rule.requireContextCue != null) {
                val inSentence = rule.requireContextCue.containsMatchIn(sentenceWithoutTarget)
                val inContext = combinedContext.isNotBlank() && rule.requireContextCue.containsMatchIn(combinedContext)
                if (!inSentence && !inContext) continue
                // Require at least one tech cue in sentence or explicit domain cue in conversation context.
                if (!inSentence && !sentenceTechnicalCue.containsMatchIn(sentenceWithoutTarget)) continue
                out.add(
                    ReplacementCandidate(
                        startIndex = start,
                        endIndex = end,
                        original = match.value,
                        replacement = rule.canonical,
                        reason = rule.reason,
                        evidence = listOf(if (inSentence) "sentence_cue" else "conversation_context"),
                    ),
                )
                continue
            }

            val hasDomain = combinedContext.isNotBlank() && rule.domainHintPattern.containsMatchIn(combinedContext)
            val hasSentenceCue = sentenceTechnicalCue.containsMatchIn(sentenceWithoutTarget)
            if (hasDomain || (rule.allowWithoutContextIfTechCueInSentence && hasSentenceCue)) {
                val evidence = buildList {
                    if (hasDomain) add("context:${rule.canonical}")
                    if (hasSentenceCue) add("sentence_tech_cue")
                }
                out.add(
                    ReplacementCandidate(
                        startIndex = start,
                        endIndex = end,
                        original = match.value,
                        replacement = rule.canonical,
                        reason = rule.reason,
                        evidence = evidence,
                    ),
                )
            }
        }
    }

    /**
     * Builds conservative space/hyphen split rules for active CamelCase terms from the user's vocabulary
     * (e.g., confirmed "GraphRAG" -> recognizes "graph rag", "DataStore" -> "data store").
     */
    private fun buildDynamicSpacedCompoundRules(activeEntries: List<TechnicalVocabularyEntry>): List<MixedRule> {
        val rules = ArrayList<MixedRule>()
        val camelSplitRegex = Regex("(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])")
        for (entry in activeEntries) {
            if (entry.ambiguous) continue
            val term = entry.term.trim()
            if (term.length < 5 || term.contains(' ')) continue
            if (!term.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' }) continue
            val parts = term.split(camelSplitRegex).filter { it.isNotEmpty() }
            if (parts.size != 2 || parts.any { it.length < 2 }) continue
            val spacedPattern = boundaryRegex("${Regex.escape(parts[0])}[ -]+${Regex.escape(parts[1])}")
            rules.add(
                MixedRule(
                    pattern = spacedPattern,
                    canonical = term,
                    domainHintPattern = TechnicalVocabularyMatcher.compileBoundaryRegex(term),
                    reason = AsrCorrectionReason.VOCABULARY_CANONICAL,
                    allowWithoutContextIfTechCueInSentence = true,
                ),
            )
        }
        return rules
    }

    private fun findSentenceBounds(text: String, start: Int, end: Int): Pair<Int, Int> {
        val sentenceStart = if (start <= 0) 0 else text.lastIndexOfAny(sentenceDelimiters, start - 1) + 1
        val sentenceEnd = if (end >= text.length) text.length else text.indexOfAny(sentenceDelimiters, end).let {
            if (it < 0) text.length else it
        }
        return sentenceStart to sentenceEnd
    }

    private val pureEnglishDeterminerBefore = Regex("(?i)(?<![A-Za-z0-9_])(?:a|an|the|this|that|my|your|our|their|his|her)$")
    private val cjkCharRegex = Regex("[\\p{IsHan}]")

    private fun hasDeterminerBeforeInPureEnglish(sentence: String, localStart: Int): Boolean {
        if (cjkCharRegex.containsMatchIn(sentence)) return false
        val before = sentence.substring(0, localStart).trimEnd()
        return before.isNotEmpty() && pureEnglishDeterminerBefore.containsMatchIn(before)
    }

    private fun boundaryRegex(inner: String): Regex =
        Regex("(?i)(?<![A-Za-z0-9_])(?:$inner)(?![A-Za-z0-9_])")
}
