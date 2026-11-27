# 技术分享：RocketMQ 原理与实战

- 讲者：天宇
- 日期：2026-11-09
- 默认设定：30 分钟 + 5 分钟 Q&A，听众为后端/Java 工程师（多数用过 MQ，但不清楚内部机制）
- 一句话目标：听完能回答"RocketMQ 凭什么做到高吞吐 + 强消息能力、顺序/事务/延迟消息分别怎么实现、线上出问题（重复、积压、乱序）我该往哪查"

> ⚠️ 讲前提醒：本场涉及大量**版本相关**的细节（4.x vs 5.x、默认参数、DLeger/LiteTopic/Timer/Pop 等能力的可用版本）。
> 现场请先说明团队实际使用的版本，具体默认值以官方文档与自建集群配置为准。笔记末尾有"版本待核对清单"。

---

## 0. 开场钩子（2 分钟）

三个可选开场（挑一个）：

1. **场景反差**：双 11 零点，订单创建要发短信、加积分、通知物流 —— 同步调用把 RT 从 20ms 拉到 800ms，且任意一个下游挂掉整个下单就失败。MQ 在这里做了什么。
2. **面试题切入**：`RocketMQ 怎么保证消息不丢？` —— 现场举手，能说出"生产者+Broker+消费者三段"的人不多，引出本场主线。
3. **踩坑复盘**：一次线上"消息重复消费导致优惠券发了两次"的故障（最贴近听众，效果最好）。

贯穿全场的主论点：
> MQ 不是"异步调用工具"，它是**用一致性换响应时间的取舍系统**。
> RocketMQ 的价值在于：既有 Kafka 级别的吞吐，又有业务系统真正需要的**顺序、事务、延迟、重试、死信、Trace** 这些"消息中间件的 DB 能力"。

---

## 1. 为什么需要 MQ & RocketMQ 定位（3 分钟）

### 1.1 MQ 的三大经典价值
| 价值 | 解决的问题 | 代价 |
|---|---|---|
| 解耦 | 上游不感知下游增减 | 最终一致，链路变长 |
| 异步 | 非核心链路移出主流程，RT↓ 吞吐↑ | 用户体验需补偿（"处理中"态） |
| 削峰 | 流量洪峰由队列吸收，保护 DB | 需要背压/积压处理与幂等 |

反面也讲一句（避免"为了 MQ 而 MQ"）：
- **不该用 MQ 的场景**：需要同步拿到结果（查询）、强一致写、数据量极小但要求实时、能用一次 RPC 解决的事。
- 引入 MQ 的成本：一致性、幂等、运维、调试难度、消息追溯。

### 1.2 RocketMQ 是什么
- 前身阿里 MetaQ，2012 年起支撑交易链路；2015 开源，Apache 顶级项目。
- 关键设计取向：**为业务消息场景设计**（金融交易、订单、状态机），而非日志流。
- 4.x：Java，NameServer + Broker，久经双 11 考验。
- 5.x：向"云原生 + 存算分离 + 多协议 + 轻量订阅"演进（Proxy、gRPC、Pop 消费、定时消息任意时间、分级存储、优先级消息等）。

### 1.3 与同类对比（一页表，快速过）
| 维度 | RocketMQ | Kafka | RabbitMQ | Pulsar |
|---|---|---|---|---|
| 定位 | 业务消息 / 事务 | 日志流 / 大数据管道 | 企业灵活路由 | 云原生统一消息 |
| 吞吐 | 高（百万级/集群） | 极高 | 中（万级） | 高 |
| 延迟 | ms | ms（批量下更高） | 亚 ms | ms |
| 顺序 | 分区内有序 + 强顺序 API | 分区内有序 | 队列有序 | 分区内有序 |
| 事务消息 | ✅ 原生 2PC + 回查 | ⚠️ 依赖 Kafka Transaction（偏 Exactly-once 流处理） | ❌（只有 confirm） | ⚠️ |
| 延迟/定时 | ✅ 18 级 / 5.x 任意时间 | ❌（自己做） | ✅ TTL/DLX | ✅ |
| 消息轨迹/回溯 | ✅ Trace + 按时间回溯 | ✅ 按 offset/时间 | ❌ | ✅ |
| 过滤 | Tag / SQL92 | ❌（消费端） | Routing Key / Exchange | Multi-topic |
| 运维心智 | 中（NameServer 极简单） | 高（分区/再均衡/ISR） | 中 | 高（组件多） |

结论句：**国内业务系统默认选 RocketMQ；日志分析选 Kafka；协议异构复杂路由选 RabbitMQ；要存算分离多租户选 Pulsar/RocketMQ 5.x。**

---

## 2. 架构与核心概念（5 分钟）

### 2.1 四个组件
```
          ┌────────────┐  注册路由   ┌─────────────┐
Producer ─►│ NameServer │◄───────────│   Broker     │  (Master/Slave, DLeger)
          └─────┬──────┘  心跳/拉路由│  CommitLog   │
                │ 拉路由              ConsumeQueue │
Consumer ◄──────┴──────────────────── IndexFile    │
```
- **NameServer**：近乎无状态的注册中心，节点之间**不通信**（AP 取向，允许短暂路由不一致）。Broker 定时心跳注册，NameServer 定时剔除失联节点。**极其简单 = 极其稳定**，这是 RocketMQ 运维口碑好的关键。
- **Broker**：存储 + 读写服务 + 主从复制 + 索引。
- **Producer / Consumer Group**：消费者以 **Group** 为单位做负载分摊与 offset 管理。
- 5.x 增加 **Proxy** 层（协议转换、无状态接入层、支持 gRPC/多语言、支持存算分离）。

### 2.2 存储三件套（本场最"有货"的图）
```
所有 Topic 的消息 ──顺序写──►  CommitLog（单文件默认 1GB，环形文件）
                                  │  异步构建
                                  ├──────► ConsumeQueue（逻辑队列，每条定长记录：
                                  │           msgOffset(8B) + msgSize(4B) + tagHashcode(8B)）
                                  └──────► IndexFile（按 key/msgId 的哈希索引 → 支持消息查询）
```
为什么这套设计同时拿到"高吞吐"和"灵活消费"：
- **写**：所有 topic 混在一条 CommitLog 上 → 磁盘**纯顺序写**，避开随机 I/O；配合 mmap/内存映射 + PageCache。
- **读**：ConsumeQueue 定长条目 → 一条消息最多 2 次 I/O（查 CQ → 读 CommitLog），且顺序度好于随机；消费位点就是**队列下标 × 20**。
- **多订阅友好**：新增一个订阅组不需要拷贝数据（对比 RabbitMQ 每队列一份）→ topic 数/队列数扩张成本低。
- 代价：单条消息体积差异大时，读 I/O 局部性变差；CommitLog 需要后台清理（过期删除 / 磁盘水位）。

> 讲这里可以对比 Kafka：Kafka 每个 partition 一个日志段（多文件顺序写），topic 多了会退化成随机写；RocketMQ 反过来 —— 存储一份、消费多份。**这是两者最大的哲学差异，也是 Kafka 不适合海量 topic 的原因。**

---

## 3. 一次消息的完整生命周期（3 分钟）

```
Producer: 选 Topic → 从 NameServer 拿路由（定时刷新）→ 选 MessageQueue（默认轮询）
        → 发送（同步/异步/单向）→ Broker 主写
Broker:  校验 → 写 CommitLog →（同步刷盘等落盘 / 异步刷盘）→（同步复制等 Slave / 异步复制）
        → 返回 ACK → 后台 ReputMessageService 构建 ConsumeQueue/IndexFile
Consumer: PushConsumer 本质是 Pull + 长轮询 → 拉取 → 线程池消费 → ACK → 提交 offset
失败:    消费失败 → 重试队列 %RETRY%Group（间隔递增）→ 超过次数 → 死信队列 %DLQ%Group
```
三个必须点出来的细节：
1. **发送重试**：同步发送失败会换 Broker 重试（默认若干次），所以"消息没发出去"和"发了但超时"要区分 —— 超时可能已经落盘 → **重复来源之一**。
2. **长轮询**：Broker 没新消息时把请求挂起一段时间再返回（避免空轮询、也避免高延迟），所以 PushConsumer 有实时性但不是"推"。
3. **构建 CQ 是异步的** → 消息已落盘但可能几百毫秒内不可见（对"写完马上读"的场景有影响）。

---

## 4. 可靠性：三段论（5 分钟，听众最关心）

### 4.1 生产端（不丢）
- 用**同步发送**并检查 `SendResult.status == SEND_OK`；
- `ONEWAY` 不等结果 → 可能丢，只适合埋点日志；
- 失败重试（换 Broker），但要配合**幂等**（重试 = 重复）；
- 事务消息保证"本地 DB 写"与"消息发送"的原子性（见第 6 节）。

### 4.2 Broker 端（不丢）
| 维度 | 选项 | 说明 |
|---|---|---|
| 刷盘 | 同步刷盘 `SYNC_FLUSH` | 落盘才 ACK，性能明显下降 |
|      | 异步刷盘 `ASYNC_FLUSH`（默认） | 靠 PageCache，Broker 宕机可能丢内存中的数据 |
| 复制 | 同步复制 `SYNC_MASTER` | Master 等 Slave 落盘 → 双机才 ACK |
|      | 异步复制 `ASYNC_MASTER` | 吞吐高，Master 宕机有丢消息窗口 |
|      | DLeger（Raft 多副本） | 自动选主、多数派写入，生产强推 |
- 黄金组合："同步刷盘 + 同步复制/DLedger 多数派" 才算真正不丢，代价是吞吐/延迟 → **现场强调"要不要不丢"其实是业务分级问题**：优惠券/资金要，埋点不用。

### 4.3 消费端（不丢）
- offset 在**业务处理成功之后**才提交（RocketMQ 是 `at-least-once`，不是 exactly-once）；
- 消费返回值必须正确：`CONSUME_SUCCESS` / `RECONSUME_LATER`，**catch 住异常但不返回失败 = 消息被吞**（最常见的线上事故之一）；
- 重试次数耗尽 → 死信队列，**必须有死信监控与人工/自动补偿**（默认不处理死信等于丢消息）；
- 消费超时/重平衡 → 重复投递 → 幂等兜底。

### 4.4 语义真相（务必讲清）
> RocketMQ 提供的是 **at-least-once**（默认）；想要 effectively-once，只能靠**消费端幂等**。
> "顺序 + at-least-once + 重试"三者叠加时行为会变复杂（见第 5 节坑）。

---

## 5. 顺序消息（3 分钟）

- 全局顺序：一个 topic **只有一个队列**（吞吐上限=单机单队列，一般不实用）。
- **分区顺序（主流）**：同一业务键（订单号/用户 ID）路由到同一 MessageQueue，队列内严格有序。
  - 生产端：`MessageQueueSelector` + `arg = orderId.hashCode() % queueNum`（注意 Math.abs 与 Integer.MIN_VALUE 陷阱）。
  - 消费端：`MessageListenerOrderly` + 队列加锁串行消费（consumeThreadMin 对顺序消费的意义与并发模式不同）。
- **坑（重点讲）**：
  1. 顺序消费失败会**原地重试并阻塞该队列**（不能跳过，否则乱序）→ 一条坏消息卡死整个队列；必须设 `maxReconsumeTimes` + 兜底。
  2. **扩队列 = 路由改变**（`% queueNum` 变了）→ 同一订单落到不同队列 → 顺序破坏。扩容期间要做灰度/停机或按队列数一致性哈希。
  3. 队列不可用时（Broker 宕）会换队列 → 短暂乱序，业务侧要有版本号/状态机兜底。
- 通用建议：**用业务状态机（状态只能前进 + 版本号）代替对中间件的顺序依赖**。

---

## 6. 事务消息（3 分钟，最有含金量的机制之一）

### 6.1 要解决的问题
本地事务（写订单表）与消息发送（通知库存）跨两个资源，无法用一个 DB 事务包住 → 需要 2PC 变体。

### 6.2 流程（半消息 + 回查）
```
1. Producer 发送 Half Message（对消费者不可见，挂在内部重试 topic）
2. Broker ACK 半消息
3. Producer 执行本地事务
4. 本地事务成功 → commit（转成正式消息，可见）；失败 → rollback
5. 若第 4 步没收到（进程崩溃/网络断）→ Broker 定时**回查**本地事务状态
   → Producer 端实现 checkLocalTransaction()，用业务表状态判断 → commit/rollback/UNKNOW
```
### 6.3 落地要点与坑
- 回查必须**幂等且可靠**：靠"本地事务表/订单状态字段"判断，而不是靠内存标记。
- 回查有次数/间隔上限（超限默认丢弃 → 消息没发出去）→ 必须有回查失败告警。
- 半消息长期不可见：别指望它做"发送即完成"。
- 消费端依旧 at-least-once → 下游必须幂等。
- 替代方案对比（可讲一句）：**本地消息表 / Outbox 模式**更朴素、可迁移、不依赖中间件；事务消息少写一套表，但有厂商绑定与回查复杂度。

---

## 7. 延迟 / 定时消息（2 分钟）

- **4.x**：`setDelayTimeLevel(3)` → 固定 18 个级别（1s/5s/10s/30s/1m/2m/3m/4m/5m/6m/7m/8m/9m/10m/20m/30m/1h/2h）。
  - 实现：发到内部延迟 topic（SCHEDULE_TOPIC_XXXX），按级别一个队列，后台定时任务到点再"转回"原 topic。
  - 所以它本质是**消息重投**，到点时间与队列积压有关 → **不保证准时，只保证"不早于"**（"订单 30 分钟未支付自动关闭"够用，秒杀准点开抢不够用）。
- **5.x**：支持**任意时间**定时（秒级/毫秒级时间戳），内部用时间轮（timer wheel）实现，有最大延迟上限（如天级，以版本配置为准）。
- 典型场景：订单超时关闭、重试退避、账单/对账延迟触发、活动准点生效、验证码过期回收。
- 没有延迟消息时怎么办（Kafka 方案对比）：分层 topic / Redis ZSet / 数据库轮询 —— 引出"RocketMQ 的开箱能力值不值钱"。

---

## 8. 消息过滤与检索（2 分钟）

- **Tag 过滤**（一、二级）：Broker 端先比 `tagHashcode`（20 字节 CQ 记录里就带了）→ **粗筛、省磁盘 I/O**；客户端再按 Tag 字符串精确比对（因为 hashcode 会碰撞）。
  - 讲一句：所以 Tag 过滤省的是"读消息体的开销"，**不省网络带宽的绝对量级**（碰撞/多 Tag 时仍有拉取）。
- **SQL92 属性过滤**：按用户属性做条件（`region='SH' AND amount > 100`），需 Broker 开启属性过滤开关，性能低于 Tag（无法用 hashcode 预筛，可能读全量消息头）。
- **按 Key / msgId 查消息**：靠 IndexFile；这是排障利器 —— 现场演示"用订单号搜出这条消息的投递记录"，比讲十页原理有用。
- **消息轨迹（Trace）**：开启后可看"发送耗时、落在哪个队列、何时被哪个消费者消费、重试了几次"。生产环境必开（或至少排障时临时开）。

---

## 9. 消费模型与再均衡（3 分钟）

- 消费方式：`PushConsumer`（推荐，内部长轮询）、`SimpleConsumer`（5.x，手动 ack / 不可见时间，适合流式和精细控制）、原生 `PullConsumer`（自己管队列，易错）。
- 集群模式（同 Group 分摊队列，一条消息一个实例消费） vs **广播模式**（每实例都收；生产上用"集群 + 各自 Group"或直接配置中心替代，广播模式易出问题）。
- **Rebalance**：客户端定时（默认几十秒）在本地计算队列分配（平均分配 / 一致性哈希等策略）。
  - 特点：分配计算在**消费者自己**做，靠 NameServer/Broker 提供队列与在线消费者列表；
  - 坑：扩缩容/发布过程中会出现**短暂重复消费**和**队列空窗**；实例数 > 队列数 → **多出来的实例完全空闲**（最常见的"为什么我加了机器没效果"）。
- **性能与流控参数**（给一张表，讲"调优的三个层次"）
  | 层次 | 参数 | 直觉 |
  |---|---|---|
  | 生产 | 异步发送、批量发送、`maxMessageSize` | 减少 RTT 与 syscall |
  | Broker | 刷盘方式、复制方式、`mappedFileSize`、清理策略、发送限流 | 磁盘与内存水位是瓶颈源 |
  | 消费 | `consumeThreadMin/Max`、`pullBatchSize`、`consumeMessageBatchMaxSize`、`pullThresholdForQueue`（本地缓冲流控）、队列数 | **消费能力 = 队列数 × 单队列并行度** |
- 关键公式（值得板书）：
  > **单 Topic 的最大消费并行度 = MessageQueue 数量**（同一 Group 内）。所以队列数要按目标吞吐/单线程能力提前规划，事后加队列有乱序风险。

---

## 10. 高频线上问题手册（4 分钟，Q&A 弹药库）

### 10.1 消息重复怎么办（一定会被问）
根因：at-least-once + ① 发送超时重试实际已成功；② 消费成功但 offset 未及时提交；③ 重平衡/实例重启；④ 消费耗时超过超时时间。
解法（按可靠性排序）：**业务唯一键 + 去重表（DB 唯一索引，最可靠）** / Redis SETNX+TTL（快但有窗口）/ 状态机幂等（只允许前进）/ 版本号或 CAS 更新。
金句：**"幂等不是'判断一下有没有处理过'，是'同一消息处理 N 次与处理 1 次对业务状态的影响完全相同'。"**

### 10.2 消息积压怎么办
1. 先判断：消费能力不足 / 下游异常重试风暴 / 队列数不够 / 单条处理耗时（如循环里同步调 RPC）；
2. 立即止血：关掉非核心消费、跳过（改 offset）或降级、扩容消费者（**先确认队列数够**，否则扩机器无效）；
3. 结构化解法：**新建一个队列数更多的临时 topic，写一个"搬运"消费者把积压消息原样转发过去，再由 N 倍消费者并行处理**（经典手段，现场务必讲这个）；
4. 事后：加队列、拆 topic、消费端批量化/异步化、做好积压告警（`Broker` 侧堆积量 + 消费延迟差值）。

### 10.3 顺序 / 事务 / 重试互相打架
- 顺序消费失败会阻塞队列 → 与"别积压"冲突 → 需 `maxReconsumeTimes` + 死信人工介入；
- 事务消息的回查与顺序消费不能同时保证全局顺序 → 业务侧用版本号兜底；
- 延迟重试（RECONSUME_LATER 后间隔递增）会让"消息乱序到达"，对状态机敏感的场景要显式容忍。

### 10.4 其他易踩
- Topic/Group 未申请（新环境忘记建）→ 发送直接失败；
- 消息体超大小限制（默认 4MB 级）→ 大对象改"传 ID + 下游回查/对象存储"；
- 一个 Group 订阅多个 Topic 且**订阅关系不一致**（不同机器 Tag 不同）→ 消息"莫名丢失"（RocketMQ 经典故障，必讲）；
- 广播模式下 offset 存本地 → 容器重建即丢位点；
- Tag 与 SQL 过滤混用、Key 不设置导致无法排障；
- 消费者 `catch(Exception)` 后返回 SUCCESS（吞消息）；
- 容量：单 topic 队列数与 Broker 数、PageCache 命中率、磁盘水位（默认到 85%/90% 触发强清理）。

---

## 11. 5.x 演进（2 分钟，收尾用）

讲三点即可，别陷进细节：
1. **存算分离 + Proxy**：接入层无状态（协议转换、多语言 gRPC、支持 K8s 弹性），存储层独立扩展；支持**分级存储**（热 CommitLog 在本地 SSD，冷数据下沉对象存储）→ 保留期从 3 天扩到月级而成本可控。
2. **Pop 消费模型**：队列不再被某个消费者"独占"，Broker 端为每条消息发"租约/不可见时间" → **无需重平衡、实例数与队列数解耦、天然抗积压、支持共享消费**。这是对 4.x 最大痛点（队列数=并行度、扩缩容重复消费）的正面回答。
3. **能力补齐**：任意时间定时消息、优先级消息、轻量主题（海量小 topic 场景，如 AI/事件驱动/每用户一队列）、消息可观测增强。
   > 现场提醒：这些能力的具体版本与成熟度以所用发行版为准，别在生产首日就全上。

---

## 12. Demo（现场跑 / 录屏二选一）

### 12.1 本地起一套
```bash
docker run -d --name rmqnamesrv -p 9876:9876 apache/rocketmq:5.3.0 sh mqnamesrv
docker run -d --name rmqbroker -p 10911:10911 -p 10909:10909 \
  -e "NAMESRV_ADDR=host.docker.internal:9876" apache/rocketmq:5.3.0 sh mqbroker -c /home/rocketmq/rocketmq-5.3.0/conf/broker.conf
# 控制台
docker run -d --name rmqdashboard -p 8080:8082 -e "dashboard.config.namesrvAddr=host.docker.internal:9876" apacherocketmq/rocketmq-dashboard
```
（镜像 tag、路径、参数按你实际版本调整；建议提前跑通并准备录屏兜底。）

### 12.2 生产者（同步发送 + Key/Tag）
```java
DefaultMQProducer p = new DefaultMQProducer("order_producer_group");
p.setNamesrvAddr("127.0.0.1:9876");
p.setRetryTimesWhenSendFailed(2);      // 注意：重试会带来重复 → 消费端必须幂等
p.start();

Message m = new Message("ORDER_TOPIC", "TagA", /* key = 业务唯一键，用于查询/轨迹 */ "orderNo-123456",
        json.getBytes(StandardCharsets.UTF_8));
m.putUserProperty("region", "SH");
SendResult r = p.send(m, (qs, msg, arg) -> qs.get(Math.abs(arg.hashCode()) % qs.size()), orderId);
System.out.println(r.getSendStatus() + " " + r.getMsgId());
```

### 12.3 并发消费者（正确返回状态）
```java
DefaultMQPushConsumer c = new DefaultMQPushConsumer("order_consumer_group");
c.setNamesrvAddr("127.0.0.1:9876");
c.subscribe("ORDER_TOPIC", "TagA");                    // 同一 Group 的订阅关系必须完全一致！
c.setConsumeThreadMin(20); c.setConsumeThreadMax(64);
c.registerMessageListener((MessageListenerConcurrently) (msgs, ctx) -> {
    for (MessageExt e : msgs) {
        try {
            if (dedupService.alreadyProcessed(e.getKeys())) continue; // 幂等
            orderService.handle(new String(e.getBody(), StandardCharsets.UTF_8));
            dedupService.markDone(e.getKeys());
        } catch (Exception ex) {
            log.error("consume failed, keys={}", e.getKeys(), ex);
            return ConsumeConcurrentlyStatus.RECONSUME_LATER;         // 千万别吞异常返回 SUCCESS
        }
    }
    return ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
});
c.start();
```

### 12.4 演示脚本（时间不够就砍到 1+2）
1. 发 10 条 → Dashboard 看队列分布与消息查询（用 Key `orderNo-123456` 精确定位）；
2. `TagA/TagB` 混发 → 展示 Tag 过滤与"订阅关系不一致"造成的诡异丢失；
3. 抛异常 → 看 `%RETRY%` 重试间隔递增 → 第 N 次进 `%DLQ%`（死信）→ 强调死信监控；
4. `setDelayTimeLevel` 30s → 看时间戳与可见时间；
5. 停掉一个消费者实例 → 观察重平衡与**短暂重复消费**（幂等价值实证）；
6. 队列 4 个、消费者起 8 个实例 → 演示"4 个空闲"，直观解释并行度上限。

---

## 13. 一页总结

- 架构极简（NameServer 无状态）+ **CommitLog 顺序写 / ConsumeQueue 定长索引** = 高吞吐且支持海量 topic 多订阅。
- 可靠性要**三段一起看**：生产重试与 ACK 语义、Broker 刷盘与复制、消费提交时机；默认 at-least-once，**幂等是消费端的义务，不是可选项**。
- 业务消息能力是差异化：**顺序（分区+锁队列）、事务（半消息+回查）、延迟（级别/时间轮）、过滤（Tag hashcode 预筛）、Trace/Key 检索**。
- 吞吐上限公式：**并行度 = 队列数**；扩机器前先加队列，但加队列会破坏分区顺序 → 提前规划。
- 5.x 用 **Pop 消费 + 存算分离**正面解决重平衡与成本问题，值得列入下一代选型考虑。
- 反面提醒：能用一次同步 RPC 说清的别上 MQ；上了 MQ 就要接受最终一致并配齐监控（积压、死信、消费延迟、磁盘水位）。

---

## 附 A：时间分配（30 分钟 / 15 分钟两版）

| 段落 | 30' | 15' |
|---|---|---|
| 开场 + 定位 + 对比表 | 5 | 3 |
| 架构 + 存储三件套 | 5 | 3 |
| 生命周期 + 可靠性三段 | 5 | 2 |
| 顺序 / 事务 / 延迟 | 6 | 3（只讲事务） |
| 过滤 / 消费模型 / Rebalance | 3 | 1 |
| 线上问题手册（重复 + 积压） | 4 | 2 |
| 5.x + Demo | 4 | 1（只放录屏截图） |
| 总结 + Q&A | 5 | 2 |

15 分钟版删减建议：去掉 2.2 细节、顺序消息与延迟消息，只保留"存储哲学 + at-least-once 与幂等 + 事务消息流程 + 重复/积压两题 + 对比表结论"。

## 附 B：Q&A 速答（提前想好答案）
- **Kafka 也有顺序，为什么不用 Kafka？** 事务消息、延迟消息、Tag/SQL 过滤、按 Key 检索、Trace、海量 topic 下的存储成本。
- **能做到 exactly-once 吗？** 中间件层面不保证；业务幂等 = effectively-once。Kafka 的事务/exactly-once 也仅限流处理内部闭环。
- **为什么不直接用 Redis Stream / DB 轮询？** 小量可以；缺持久化语义与堆积治理、消费组能力弱、轮询打库。
- **单条消息多大合适？** 建议 KB 级，超限传 ID + 回查；大消息会拖垮 PageCache 命中与 CQ 构建。
- **Topic 怎么设计？** 按业务域拆、按消费组需求拆，别按"每个用户一个 topic"（除非用 5.x 轻量主题能力）。
- **压测怎么测？** 关注 P99 而非均值；同步刷盘/异步刷盘差异、消息大小分布、队列数、消费者线程数与下游依赖（DB）瓶颈。

## 附 C：版本待核对清单（讲前 30 分钟过一遍）
- [ ] 团队/公司实际版本（4.9.x 还是 5.x），5.x 是否已含 Pop、任意时间定时、优先级、轻量主题
- [ ] 默认值：18 个延迟级别表、重试次数与间隔表、事务回查次数/间隔、最大消息体大小、长轮询 hold 时间、rebalance 间隔、消费线程默认值、磁盘清理水位
- [ ] 内部规范：Topic/Group 申请流程、环境差异（是否已上云/托管版）、监控与死信告警是否已接入
- [ ] Demo 是否跑得通（镜像 tag、broker.conf 路径、Dashboard 端口），录屏兜底是否就绪

## 附 D：与上一份笔记的衔接（可选彩蛋）
可把话题接回 `agent-scope-demo`：Agent 的会话日志/记忆写入若走同步调用会拖慢对话，用 MQ 做"会话事件 → 记忆抽取/向量化入库"的异步管道，正好串上《向量数据库》那场的内容 —— 两场分享形成"消息队列 + 向量检索 = 记忆系统"的连续叙事。
