# 长期记忆

## 用户信息
- 用户名字：天宇

## 进行中任务
- 2026-11-09：天宇正在准备一个技术分享，主题尚未最终确认，需要笔记/文档协助。
  - 当前候选主题：`agent-scope-demo` Java 项目。

## 技术分享候选项目：agent-scope-demo
- 项目线索路径：`D:\workspace\java_projects\study_projects\agent-scope-study\agent-scope-demo`
- 项目类型：Maven Java 项目，Java 版本为 17，`groupId` 为 `edu.whpu`
- 根目录包含：`pom.xml`、`src/`、`target/`、`.idea/`、`.mvn/`
- 主要依赖：`io.agentscope:agentscope-harness:2.0.3`，并涉及 DashScope 模型扩展依赖
- 主示例文件：`src/main/java/edu/whpu/App.java`
- `App.java` 中配置了 `HarnessAgent`：
  - Agent 名称与 `agentId`：`note-taker`
  - 系统提示：你是一个帮助用户做笔记的助手
  - 模型：`dashscope:qwen3.8-flash`
  - workspace：`.agentscope/workspace`
  - `RuntimeContext` 设置：
    - `userId="alice"`
    - `sessionId="demo-session"`
- 2026-11-09：技术分享主题已确定 = 向量数据库（Vector Database）；笔记产出在 `.agentscope/workspace/notes/vector-db-tech-talk.md`（含问题建模、ANN 三大家族 HNSW/IVF+PQ/量化、工程能力、选型对比、pgvector+Milvus demo、内存估算、坑清单、30/15 分钟时间分配）
- 分享默认设定（待天宇确认）：30 分钟 + 5 分钟 Q&A，听众为后端/Java 工程师

- 2026-11-09：新增技术分享主题 = RocketMQ；笔记产出在 `.agentscope/workspace/notes/rocketmq-tech-talk.md`（定位与Kafka/RabbitMQ对比、NameServer+CommitLog/ConsumeQueue/IndexFile 存储、可靠性三段、顺序/事务/延迟消息、过滤与Trace、Rebalance与队列数=并行度、重复与积压处理手册、5.x Pop+存算分离、Java demo 代码、30/15 分钟时间分配、版本待核对清单）
- 天宇的技术分享系列笔记统一放在 `.agentscope/workspace/notes/` 下，命名 `<主题>-tech-talk.md`（已有 vector-db-tech-talk.md、rocketmq-tech-talk.md）
- 该环境未配置 TAVILY_API_KEY，web_search 不可用；涉及产品版本/默认参数时需声明不确定性并给出"讲前核对清单"
