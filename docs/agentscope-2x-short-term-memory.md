# AgentScope Java 2.x 短期记忆原理（源码级分析）

> 分析对象：`io.agentscope:agentscope-core:2.0.3`、`io.agentscope:agentscope-harness:2.0.3`（Maven Central sources jar）。
> 行号会随版本漂移，建议按「类名 + 方法名」定位；文末附源码获取方式。

## 0. 一句话结论

**2.x 没有独立的“短期记忆组件”。** 短期记忆由四部分组成：

1. `AgentState.context` —— 唯一权威的消息工作区；
2. `AgentStateStore` —— 按 `(userId, sessionId)` 把整份状态落盘/恢复；
3. Harness 中间件 —— 对 context 做压缩（Compaction）与工具结果驱逐（Eviction）；
4. 会话转录（Transcript）—— 把完整历史写成 JSONL 供检索，但不参与状态恢复。

1.x 的 `Memory` 接口在 2.0 已标记 `@Deprecated(forRemoval = true)`，只保留三个兼容适配器。

---

## 1. 全景分层图

```mermaid
flowchart TB
    subgraph L1["① 接入层：会话身份"]
        A1["call(messages, RuntimeContext)"]
        A2["slotKey = userId + sessionId"]
        A3["同 session 串行，跨 session 并行"]
    end

    subgraph L2["② 运行时短期记忆：AgentState"]
        B1["context: List of Msg（唯一权威工作记忆）"]
        B2["summary：占位字段，压缩已不再使用"]
        B3["toolContext / permissionContext / planMode 等"]
    end

    subgraph L3["③ 上下文治理：Harness 中间件"]
        C0["WorkspaceContextMiddleware：注入 AGENTS.md / MEMORY.md"]
        C1["CompactionMiddleware：按 token 或消息数压缩"]
        C2["ToolResultEvictionMiddleware：超大工具结果落盘"]
        C3["TranscriptMiddleware：每次调用后写会话 JSONL"]
    end

    subgraph L4["④ 持久化层：AgentStateStore"]
        D1["JsonFileAgentStateStore"]
        D2["agent_state.json（整份状态，含 context）"]
        D3["sessions/sessionId.jsonl（LLM 可见上下文）"]
        D4["sessions/sessionId.log.jsonl（完整历史）"]
    end

    subgraph L5["⑤ 长期记忆（短期记忆边界之外）"]
        E1["memory/YYYY-MM-DD.md（每日台账）"]
        E2["MEMORY.md（注入系统提示）"]
    end

    A1 --> A2 --> A3 --> B1
    B1 --> C0 --> C1 --> C2
    C1 -->|"摘要消息 + 保留尾部"| B1
    C2 -->|"占位符 + 文件路径"| B1
    B1 -->|"call 结束"| D1 --> D2
    B1 --> C3 --> D3
    C3 --> D4
    E1 --> E2 --> C0
    D2 -->|"下次 call 重新加载"| B1
```

### 分层职责

| 层 | 组成 | 是否参与模型输入 | 是否持久化 |
| --- | --- | --- | --- |
| 运行时记忆 | `AgentState.context` | 是（全量） | 随 `agent_state.json` 持久化 |
| 上下文治理 | Compaction / Eviction | 改写后才输入 | 压缩结果会持久化 |
| 状态持久化 | `AgentStateStore` | 否 | 是 |
| 会话转录 | `SessionTree` / JSONL | 否（供 `session_search` 检索） | 是 |
| 长期记忆 | `MEMORY.md` / daily 文件 | 部分注入系统提示 | 是 |

---

## 2. 数据结构：`AgentState.context` 就是短期记忆本体

`io.agentscope.core.state.AgentState` 实现 `State` 标记接口，是 per-(agent, userId, sessionId) 的可变状态。它不只是“消息列表”，而是**恢复一次对话所需的全部运行时状态**。

### 2.1 字段全貌

```java
@JsonPropertyOrder({
    "session_id", "user_id", "summary", "context", "reply_id",
    "cur_iter", "shutdown_interrupted", "permission_context",
    "tool_context", "tasks_context", "plan_mode_context"
})
public final class AgentState implements State {
    private final String sessionId;
    private final String userId;
    private String summary;
    private final List<Msg> context;
    private String replyId;
    private int curIter;
    private boolean shutdownInterrupted;
    private PermissionContextState permissionContext;
    private final ToolContextState toolContext;
    private final TaskContextState tasksContext;
    private final PlanModeContextState planModeContext;
    private transient volatile InterruptControl interruptControl; // 不序列化
}
```

| 字段 | JSON key | 类型 | 作用 |
| --- | --- | --- | --- |
| `sessionId` | `session_id` | `String` | 会话标识；缺省时生成 32 位 hex |
| `userId` | `user_id` | `String`（可空） | 用户标识；`null` = 匿名/单租户 |
| `summary` | `summary` | `String` | 遗留字段，压缩已不再写入 |
| `context` | `context` | `List<Msg>` | ★ 对话消息缓冲区（短期记忆本体） |
| `replyId` | `reply_id` | `String` | 本轮回复 ID；缺省时生成 32 位 hex |
| `curIter` | `cur_iter` | `int` | 当前 ReAct 迭代轮次 |
| `shutdownInterrupted` | `shutdown_interrupted` | `boolean` | 进程关闭导致的中断标记 |
| `permissionContext` | `permission_context` | `PermissionContextState` | 权限模式、工作目录等 |
| `toolContext` | `tool_context` | `ToolContextState` | 已激活的工具组 |
| `tasksContext` | `tasks_context` | `TaskContextState` | 后台任务状态 |
| `planModeContext` | `plan_mode_context` | `PlanModeContextState` | Plan 模式状态 |
| `interruptControl` | 无 | `InterruptControl` | 运行时中断信号，`transient` + `@JsonIgnore` |

### 2.2 构造与 JSON 契约

- 构造器私有，统一走 `AgentState.builder()`；`sessionId` / `replyId` 为 `null` 时用 `UUID` 去掉横线生成。
- `@JsonCreator static fromJson(...)` 逐字段做 null 判断后回填 Builder，因此旧文件缺字段也能反序列化。
- `toJson()` 用 `JsonUtils.getJsonCodec().toPrettyJson(this)`；`fromJsonString(json)` 是反向入口。
- `interruptControl` 使用 `transient volatile` + 双重检查锁懒加载，既不进 JSON，也不进 `equals/hashCode`。
- `equals/hashCode` 覆盖除 `interruptControl` 外的全部字段（含整个 `context`），列表变更会直接改变状态相等性。

### 2.3 拷贝语义：防御拷贝 vs 活引用

```java
/** Defensive copy of the conversation buffer. */
@JsonProperty("context")
public List<Msg> getContext() {
    return Collections.unmodifiableList(new ArrayList<>(context));
}

/** Live, mutable handle for components that append/replace messages in place. */
public List<Msg> contextMutable() {
    return context;
}
```

两点容易被忽略：

1. 这是**浅拷贝**：`ArrayList` 复制了列表结构，但 `Msg` 对象仍共享引用。中间件若原地修改某个 `Msg` 的内部 block，所有视图都会看到。
2. `Builder.context(list)` 与 `addMessage(msg)` 也都会复制/追加到内部 `ArrayList`，外部持有的原列表不会反向影响状态。

### 2.4 子状态容器

`context` 之外的四个字段同样是“记忆”的一部分：

- `PermissionContextState`：切换 `PermissionMode`、工作目录后必须重建 `PermissionEngine`，所以它必须随状态持久化；
- `ToolContextState`：保存已激活的工具组，恢复会话时同步给 `Toolkit`；
- `TaskContextState`：后台任务（如子 Agent）状态；
- `PlanModeContextState`：Plan 模式的计划内容与阶段。

`clearContext(userId, sessionId)` 只清 `context` 与 `summary`，上述四个子状态保留，并立即持久化——这正是“清空对话但保留会话配置”的实现方式。

### 2.5 `Memory` 接口的兼容层

`io.agentscope.core.memory.Memory` 已废弃，三个实现只是适配：

| 实现 | 行为 |
| --- | --- |
| `StateBackedMemory` | 读写全部代理到 `AgentState.contextMutable()` |
| `InMemoryMemory` | 1.x 的 `CopyOnWriteArrayList`，`saveTo/loadFrom` 写 `memory_messages` |
| `AgentStateMemoryView` | 只读视图，写操作抛 `UnsupportedOperationException` |

注意：`AgentState.summary` 目前是“名存实亡”的字段。压缩摘要不会写入该字段，而是作为一条 `USER` 消息放进 `context`；整个 core 中只有 `clearContext` 会 `setSummary("")`。

---

## 3. 运行时：每轮 ReAct 如何读写记忆

以 `io.agentscope.core.ReActAgent` 为例：

```
call(msgs, ctx)
 └─ beforeAgentExecution → activateSlotForContext(ctx)     // 定位/加载该会话的 AgentState
 └─ doCallInner(msgs)
      ├─ addToContext(msgs)                                 // 用户输入 append 进 context
      ├─ coreAgent() → reasoning(0)
      │    ├─ firePreReasoning(state.contextMutable(), systemMsg, ...)
      │    ├─ 中间件链 onReasoning（压缩 / 驱逐）
      │    ├─ prependSystemMsg(...) → model.stream(...)      // 系统提示只在发送前拼，不写回 context
      │    └─ 有 tool_call → acting() → 工具结果 append → reasoning(iter + 1)
      └─ saveStateToSession(scope)                           // 正常/异常都会落盘
```

四个要点：

1. **用户消息直接进 context**：`addToContext` 本质就是 `state.contextMutable().addAll(msgs)`。
2. **推理前把整个 context 交给模型**：`reasoning()` 调用 `firePreReasoning(state.contextMutable(), systemMsg, ...)`，传的是活列表，所以中间件可以原地改写历史。
3. **System Prompt 不占记忆**：`prependSystemMsg` 只在每次 `model.stream()` 前临时拼到队首，不会持久化进 context。
4. **工具结果也是记忆**：act 阶段把 `ToolResultMsg` append 回 context，参与后续每一轮推理。

补充：`InterruptedException` 分支会把已积累的推理结果写回 context（SYSTEM 中断且策略为 DISCARD 时除外），避免半途而废的内容完全丢失。

---

## 4. 持久化与恢复：按 session 槽位存取 `agent_state`

### 4.1 接口契约：`State` + `AgentStateStore`

`State` 是纯标记接口（无方法）；`AgentStateStore` 以 `(userId, sessionId, key)` 三元组寻址：

```java
public interface AgentStateStore {
    long UNVERSIONED = -1L;

    void save(String userId, String sessionId, String key, State value);
    void save(String userId, String sessionId, String key, List<? extends State> values);

    <T extends State> Optional<T> get(String userId, String sessionId, String key, Class<T> type);
    <T extends State> List<T> getList(String userId, String sessionId, String key, Class<T> itemType);

    default boolean supportsVersioning() { return false; }

    default <T extends State> VersionedState<T> getVersioned(
            String userId, String sessionId, String key, Class<T> type) {
        return new VersionedState<>(get(userId, sessionId, key, type).orElse(null), UNVERSIONED);
    }

    default long saveIfVersion(
            String userId, String sessionId, String key, State value, long expectedVersion) {
        save(userId, sessionId, key, value);
        return UNVERSIONED;
    }

    boolean exists(String userId, String sessionId);
    void delete(String userId, String sessionId);
    Set<String> listSessionIds(String userId);
}
```

语义要点：

- `userId` 可空，实现应把所有匿名会话归入同一命名空间（文件实现用 `__anon__`）；
- `getVersioned/saveIfVersion` 默认退化为“无版本、直接覆盖”，只有支持乐观锁的分布式后端才需要覆写；
- `saveIfVersion` 的约定：
  - `expectedVersion == 0`：create-if-absent；
  - `expectedVersion == UNVERSIONED`：无条件覆盖；
  - 其他：版本相等才写；冲突返回 `UNVERSIONED` 且不写；
- 列表接口要求调用方**始终传完整列表**，是否增量由实现决定（文件实现增量追加，内存实现整体替换）；
- `VersionedState<T>` 是 record：`value == null` 表示键不存在；无版本后端返回 `UNVERSIONED`，有版本后端缺键返回 `0`。

### 4.2 `JsonFileAgentStateStore` 的磁盘布局

```
<root>/
  __anon__/                       ← userId == null 的会话
    <safe(sessionId)>/
      agent_state.json            ← 整份 AgentState（含 context）
      memory_messages.jsonl       ← 仅 1.x 兼容
      memory_messages.hash
  <safe(userId)>/
    <safe(sessionId)>/
      agent_state.json
      ...
```

- 默认 root：`~/.agentscope/state`；Harness 会再拼一层 `<agentId>`，并支持 `-Dagentscope.state.home` 覆盖；
- `safe(segment)`：匹配 `^[a-zA-Z0-9_\-.]+$` 时保留原样，否则用 **Base64-URL 无填充**编码，避免路径注入与非法字符；
- 路径推导：
  - 单值：`<key>.json`
  - 列表：`<key>.jsonl`
  - 列表 hash：`<key>.hash`

### 4.3 单值写入：原子替换

```java
@Override
public void save(String userId, String sessionId, String key, State value) {
    Path file = getStatePath(userId, sessionId, key);
    ensureDirectoryExists(file.getParent());
    String json = JsonUtils.getJsonCodec().toPrettyJson(value);
    atomicWriteString(file, json);
}

private static void atomicWriteString(Path file, String content) throws IOException {
    Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
    try (BufferedWriter writer = newUtf8ReplacingWriter(
            tmp, CREATE, TRUNCATE_EXISTING, WRITE)) {
        writer.write(content);
    }
    Files.move(tmp, file, ATOMIC_MOVE, REPLACE_EXISTING);
}
```

- 先写同目录 `.tmp`，再 `ATOMIC_MOVE`，避免进程崩溃留下半个 JSON；
- 编码器对 malformed/unmappable 字符用 `U+FFFD` 替换，保证任何输入都能落盘；
- 没有文件锁，也没有 fsync：**跨进程并发写同一 session 仍可能互相覆盖**，需要分布式 store + CAS 或外部会话闸门。

### 4.4 列表写入：hash 采样 + 追加或重写

```java
String currentHash = ListHashUtil.computeHash(values);
String storedHash = readHashFile(hashFile);
long existingCount = countLines(file);

if (ListHashUtil.needsFullRewrite(values, storedHash, (int) existingCount)) {
    rewriteEntireList(file, values);          // tmp + ATOMIC_MOVE
} else if (values.size() > existingCount) {
    appendToList(file, values.subList((int) existingCount, values.size()));
}
// else: 无变化，跳过写入
writeHashFile(hashFile, currentHash);
```

`ListHashUtil` 的细节：

- 小列表（≤5 条）对所有元素取 `hashCode`；
- 大列表只采样 `[0, n/4, n/2, 3n/4, n-1]`，避免 O(n)；
- `needsFullRewrite` 三种情况：列表变短、有数据但缺 hash、已有前缀的 hash 与存储值不一致；
- 因此“中间插入/删除/修改历史消息”会触发全量重写；“只在尾部追加”才走增量。

读取则是：`get` 一次性读整个 JSON；`getList` 按行流式解析，跳过空行。删除会话会 `Files.walk` 逆序删除整个目录；`listSessionIds` 通过列目录并解码 Base64 段得到。

### 4.5 加载链路：每次调用都重新读

`ReActAgent.loadOrCreateAgentStateForSlot`：

```java
VersionedState<AgentState> versioned =
        stateStore.getVersioned(userId, sessionId, "agent_state", AgentState.class);
if (versioned.isPresent()) {
    return versioned;
}
LegacyStateLoader.LegacyLoadResult legacy =
        LegacyStateLoader.loadFromLegacySessionWithPresence(stateStore, userId, sessionId);
if (legacy.found()) {
    long version = stateStore.supportsVersioning() ? 0L : AgentStateStore.UNVERSIONED;
    return new VersionedState<>(legacy.state(), version);
}
long version = stateStore.supportsVersioning() ? 0L : AgentStateStore.UNVERSIONED;
return new VersionedState<>(freshState(...), version);
```

1. **2.x 主路径**：`agent_state` 单键整份状态；
2. **1.x 迁移**：读 `memory_messages`（JSONL）+ `toolkit_activeGroups`，重建成 `AgentState`；legacy 键没有版本，按 create-if-absent 的 `0` 处理；
3. **全新会话**：`freshState` 用 `sessionId/userId/permissionContext/activeToolGroups` 构造空状态。

`activateSlotForContext` 在每次 `call` 前执行，并明确写了设计理由：**即使本机有缓存，也重新读 store**，让多实例部署看到最新状态；一次 store 读相比 LLM 往返可以忽略。

槽位缓存与并发：

- `stateCache: Map<slot, AgentState>`、`slotVersions: Map<slot, Long>`；
- `callSerializationKey` 返回 `userId/sessionId`，同一 session 的调用被串行化，不同 session 可并行；
- 每次激活都会用 `loaded.getPermissionContext()` **重建** `PermissionEngine`，避免状态恢复后权限引擎仍是旧的。

### 4.6 写回与 CAS 冲突策略

正常结束或异常结束都会写回：

```
saveStateToSession(scope)
  ├─ syncToolkitToState(state)                  // 工具组同步进 ToolContextState
  └─ persistAgentStateCas(..., scope.loadedVersion, scope.loadedContextSize)
```

`persistAgentStateCas` 分两条路：

1. **store 不支持版本，或加载时就是 `UNVERSIONED`**：直接 `save`；
2. **支持版本**：`saveIfVersion(expectedVersion)`：
   - 成功：更新 `slotVersions`，返回新版本；
   - 冲突：`stateConflictCount++`，按 `conflictPolicy` 处理：

| 策略 | 行为 | 适用场景 |
| --- | --- | --- |
| `OVERWRITE`（默认） | 用 `UNVERSIONED` 再写一次，失败则退回 `save` | 兼容 1.x 的最后写入者获胜 |
| `FAIL` | 抛 `ConcurrentSessionModificationException`，不写 | 已启用分布式会话闸门 |
| `APPEND_MERGE` | 重新读最新 baseline，把本次新增的 `context[loadedContextSize:]` 追加进去，复制 permission 后按最新版本再 CAS；二次冲突仍抛异常 | 普通聊天轮次；**压缩轮次不安全** |

`APPEND_MERGE` 的关键参数是 `loadedContextSize`：调用开始时记录 context 长度，冲突时只合并“本 turn 新追加的消息”，不会把对方的历史覆盖掉。但压缩会重写整个 context，因此该策略对压缩轮次明确不适用。

异常路径 `saveStateAfterCallFailure`：

- 非中断异常：先尽力 `saveStateToSession`，保存失败只记日志并 `addSuppressed`，最终仍抛原始异常；
- `InterruptedException`：**不在这里保存**，交给 `handleInterrupt` 先补齐悬空 `tool_use` 对应的错误结果，再统一持久化，避免落盘“tool_use 无 result”的非法状态。

### 4.7 文件实现的局限性

`JsonFileAgentStateStore` 没有覆写 `supportsVersioning()`，所以永远是 `UNVERSIONED`——上面的 CAS 分支在默认配置下不会生效，行为等价于“最后写入者获胜”。另外：

- 每次保存都会 `toPrettyJson` 序列化整份状态，context 很大时是 O(n) 全量写；
- 列表 hash 是采样 Hash，理论上可能漏检中间元素变化（概率极低，但非强一致）；
- 多副本部署必须换成支持版本的分布式 store（如 Redis 实现），否则同一 session 漂移到两台机器会互相覆盖。

### 4.8 Harness 默认值

未显式配置时，`HarnessAgent.build()` 会自动创建 `JsonFileAgentStateStore(defaultStateDir(agentId))` 并注册给内层 `ReActAgent`：

```
~/.agentscope/state/<agentId>/<userId>/<sessionId>/agent_state.json
```

`defaultStateDir` 支持 `-Dagentscope.state.home` 覆盖根目录。

这解释了为什么每次 `build()` 出新对象，只要 `agentId / userId / sessionId` 不变，下一轮仍能恢复上一轮的 context。

---

## 5. Harness 上下文治理管线

`HarnessAgent.build()` 注册的中间件顺序（first = outermost）：

```
WorkspaceContextMiddleware    // 系统提示注入 AGENTS.md / MEMORY.md / skills
AtPathExpansionMiddleware     // @path 展开
TranscriptMiddleware          // 每次 call 结束写会话 JSONL
MemoryFlushMiddleware         // 结束异步抽取长期记忆 → memory/YYYY-MM-DD.md
MemoryMaintenanceMiddleware   // 定期合并 MEMORY.md + 过期清理
CompactionMiddleware          // onReasoning：上下文压缩
ToolResultEvictionMiddleware  // onReasoning：超大工具结果驱逐
```

### 5.1 上下文压缩：`CompactionMiddleware` + `ConversationCompactor`

#### 5.1.1 入口与执行时机

`CompactionMiddleware.onReasoning` 在**每次 LLM 推理前**执行（包括一次 `call` 内的多轮 tool 迭代）。它用 `Flux.defer` 延迟到订阅时再读状态，并先把输入拆成 system 消息与 conversation：

```java
if (messages.get(0).getRole() == MsgRole.SYSTEM) {
    systemMsg = messages.get(0);
    conversation = new ArrayList<>(messages.subList(1, messages.size()));
} else {
    conversation = new ArrayList<>(messages);
}
```

压缩成功后做两件事：

1. `applyToContext(RuntimeContext.resolveAgentState(rc, reActAgent), compacted)`：
   `contextMutable().clear(); contextMutable().addAll(compacted);`
2. 用 `[systemMsg] + compacted` 重建 `ReasoningInput`，再调用 `next.apply(...)`。

失败语义：压缩异常只降级为“不压缩”（`onErrorResume` 返回 `Optional.empty()`），绝不吞掉下游推理异常；`InterruptedException` 会继续上抛。

#### 5.1.2 配置与默认值

`CompactionConfig.Builder` 默认值：

| 配置 | 默认值 | 含义 |
| --- | --- | --- |
| `triggerMessages` | `50` | 消息条数达到即触发；`0` 关闭 |
| `triggerTokens` | `0` | `0` = 动态模式：`模型窗口 - reserved` |
| `reserved` | `20_000` | 预留给摘要提示与输出的 token |
| `keepMessages` | `20` | 静态保留尾部消息数（`keepTokens=0` 时使用） |
| `keepTokens` | `-1` | `-1` 动态；`0` 用 keepMessages；`>0` 固定预算 |
| `keepTokensMin/Max` | `2_000 / 8_000` | 动态保留预算的上下界 |
| `keepTokensRatio` | `0.25` | 动态保留预算占可用窗口比例 |
| `flushBeforeCompact` | `true` | 压缩前先抽长期记忆 |
| `offloadBeforeCompact` | `true` | 压缩前先把完整消息写 JSONL |
| `truncateArgsConfig` | `null` | **默认关闭**超长参数截断 |
| `pruneConfig` | `PruneConfig.defaults()` | 默认开启工具结果聚合裁剪 |
| `model` | `null` | 摘要模型，默认复用主模型 |

两类非 LLM 预处理的默认参数：

| 配置 | 默认值 |
| --- | --- |
| `TruncateArgsConfig.triggerMessages / triggerTokens` | `25 / 40_000` |
| `TruncateArgsConfig.keepMessages / keepTokens` | `20 / 0` |
| `TruncateArgsConfig.maxArgLength` | `2_000` 字符 |
| `TruncateArgsConfig.truncationText` | `...(argument truncated)` |
| `PruneConfig.protectTokens` | `40_000`（最近工具输出不裁剪） |
| `PruneConfig.minimumTokens` | `20_000`（可裁剪量低于此值不执行） |
| `PruneConfig.maxOutputChars` | `2_000`（head + tail 预览总长） |
| `PruneConfig.excludedTools` | `read_file / memory_search / memory_get / session_search` |

#### 5.1.3 动态阈值解析

`CompactionMiddleware.resolveEffectiveConfig` 只在 `triggerTokens == 0` 或 `keepTokens == -1` 时计算：

```java
int contextWindow = model.getContextWindowSize();

int effectiveTrigger;
if (configTrigger == 0) {
    if (contextWindow > 0) {
        effectiveTrigger = contextWindow - config.getReserved();
        if (effectiveTrigger <= 0) {
            // reserved 超过窗口：夹到半窗口，避免每次调用都触发
            effectiveTrigger = Math.max(1, contextWindow / 2);
        }
    } else {
        effectiveTrigger = CompactionConfig.FALLBACK_TRIGGER_TOKENS; // 160_000
    }
}

int effectiveKeep;
if (configKeep == -1) {
    if (contextWindow > 0) {
        int usable = contextWindow - config.getReserved();
        effectiveKeep = Math.min(8_000, Math.max(2_000, (int) (usable * 0.25)));
    } else {
        effectiveKeep = 0; // 退回 keepMessages 模式
    }
}
```

两个边界值得注意：

- `reserved >= contextWindow` 时不是负触发，而是**夹到窗口一半**并打 warn；
- 模型不上报窗口时，触发线回退 160k，保留策略回退“按消息数保留 20 条”。

#### 5.1.4 `compactIfNeeded` 的完整执行序列

```mermaid
flowchart LR
    A["输入：非 SYSTEM 消息"] --> B["truncateArgs（可选，非 LLM）"]
    B --> C["pruneToolResults（默认开启，非 LLM）"]
    C --> D{"消息数或 token 超阈值？"}
    D -->|否| Z["返回 empty，上下文不变"]
    D -->|是| E["determineCutoffIndex + findSafeCutoffPoint"]
    E --> F["flushMemories（仅前缀，可选）"]
    F --> G["offloadMessages → session JSONL"]
    G --> H["summarizePrefix：1 次 LLM 调用"]
    H --> I["摘要 USER 消息 + 保留尾部"]
    I --> J["写回 AgentState.contextMutable()"]
    J --> K["重建 ReasoningInput：system + 新 context"]
```

对应源码：

```java
List<Msg> messages = pruneToolResults(
        truncateArgs(conversationMessages, config.getTruncateArgsConfig()),
        config.getPruneConfig());

int totalTokens = TokenCounterUtil.calculateToken(messages);
if (!shouldCompact(messages, totalTokens, config)) {
    return Mono.just(Optional.empty());
}

int cutoff = determineCutoffIndex(messages, totalTokens, config);
if (cutoff <= 0) {
    return Mono.just(Optional.empty());
}

List<Msg> summaryInput = new ArrayList<>(messages.subList(0, cutoff));
List<Msg> flushInput = filterSummaryMessages(summaryInput);
List<Msg> tail = new ArrayList<>(messages.subList(cutoff, messages.size()));
```

随后按顺序组合三步异步操作：

```java
flushStep                 // 只处理 flushInput，best-effort
    .then(offloadStep)    // 写完整 messages，失败则路径为空串
    .flatMap(offloadPath -> summarizePrefix(summaryInput, config)
        .map(summary -> {
            Msg summaryMsg = buildSummaryMessage(summary,
                    offloadPath.isBlank() ? null : offloadPath);
            List<Msg> compacted = new ArrayList<>();
            compacted.add(summaryMsg);
            compacted.addAll(tail);
            return Optional.of(compacted);
        }));
```

#### 5.1.5 触发判定与 cutoff 计算

触发条件是“或”关系：

```java
if (config.getTriggerMessages() > 0 && messages.size() >= config.getTriggerMessages()) return true;
if (config.getTriggerTokens() > 0 && totalTokens >= config.getTriggerTokens()) return true;
return false;
```

`determineCutoffIndex` 先算原始 cutoff，再做安全修正：

1. **token 模式**（`keepTokens > 0`）：对“后缀 token 数”做二分查找，找最早满足 `suffix <= keepTokens` 的下标：

```java
int left = 0, right = messages.size(), candidate = messages.size();
for (int i = 0; i < maxIter && left < right; i++) {
    int mid = (left + right) / 2;
    if (TokenCounterUtil.calculateToken(messages.subList(mid, messages.size())) <= keepTokens) {
        candidate = mid;
        right = mid;
    } else {
        left = mid + 1;
    }
}
return Math.min(candidate, messages.size() - 1); // 至少保留 1 条
```

2. **消息数模式**：`size - keepMessages`，不足则返回 0。

3. **安全切点** `findSafeCutoffPoint`：如果 `messages[cutoff]` 是 `TOOL`，收集从 cutoff 起连续 TOOL 消息里的 `ToolResultBlock.id`，向前找到发出对应 `ToolUseBlock.id` 的 `ASSISTANT` 消息，把 cutoff 移到该 ASSISTANT 之前；找不到 id 则跳过整段 TOOL；仍找不到则退回“越过所有 TOOL 消息”。这样保证 `ASSISTANT(tool_use)` 与 `TOOL(result)` 永远同侧，不会产生“孤儿 tool result”。

注意 `cutoff <= 0` 时直接放弃压缩：说明整个 context 都已经在保留预算内，没有可压缩的前缀。

#### 5.1.6 参数截断：`truncateArgs`

默认关闭（`truncateArgsConfig == null`），开启后：

- 触发阈值：25 条消息或 40k token；
- 只处理 cutoff 之前的 `ASSISTANT` 消息，最近 20 条原样保留；
- 对 `ToolUseBlock.input` 中长度超过 2000 的**字符串参数**，截成前 20 字符 + `...(argument truncated)`；
- 没有修改时返回原列表引用，避免无意义拷贝。

这是纯字符串操作，不调用 LLM，用于抑制 `write_file / edit_file` 这类超长参数撑大上下文。

#### 5.1.7 工具结果裁剪：`pruneToolResults`

默认开启，逆序遍历 `TOOL` 消息：

- 跳过 `excludedTools`（`read_file`、`memory_search`、`memory_get`、`session_search`）；
- 最近的工具输出累计到 `protectTokens = 40k` 之前一律不动；
- 其余文本长度超过 `maxOutputChars = 2k` 的结果，计入 `prunableTokens` 并记录 `(msgIndex, blockIndex)`；
- 只有 `prunableTokens >= 20k` 才真正执行，否则返回原列表；
- 执行时把结果替换为“前半 1k + `...(N chars pruned)...` + 后半 1k”的预览，并保留 `id / name / role / metadata / timestamp`。

源码里的一个细节：token 统计用的是**整条 Msg**（`TokenCounterUtil.calculateToken(List.of(msg))`），因此同一条 TOOL 消息包含多个 `ToolResultBlock` 时会被重复累计，预算判断偏保守。

与 Compaction 的区别：prune 只改工具输出文本，不减少消息条数；Compaction 才会把整段前缀换成一条摘要。

#### 5.1.8 摘要调用与摘要消息构造

`summarizePrefix`：

```java
String formatted = formatMessagesForSummary(prefix);
String prompt = config.getSummaryPrompt().replace("{messages}", formatted);

List<Msg> summarizationInput = List.of(
        Msg.builder().role(MsgRole.USER)
                .content(TextBlock.builder().text(prompt).build())
                .build());

return model.stream(summarizationInput, null, null)   // 不带工具、不跑 ReAct
        .reduce(new StringBuilder(), (sb, resp) -> { /* 拼接 TextBlock */ })
        .map(StringBuilder::toString)
        .map(String::strip)
        .filter(s -> !s.isBlank())
        .defaultIfEmpty("(Summary unavailable)")
        .onErrorResume(e -> {
            if (ExceptionUtils.containsInterruptedException(e)) return Mono.error(e);
            return Mono.just("(Summarization failed: " + e.getMessage() + ")");
        });
```

消息渲染规则：

| 角色/块 | 渲染 |
| --- | --- |
| USER | `Human: ...` |
| ASSISTANT | `AI: ...` |
| TOOL | `Tool: ...` |
| `ToolUseBlock` | `[tool_call: <name>]` |
| `ToolResultBlock` | `[tool_result: <name>] <text>`，文本最多 500 字符 |

默认摘要提示词要求四个固定段落：`SESSION INTENT / SUMMARY / ARTIFACTS / NEXT STEPS`（见 `CompactionConfig.DEFAULT_SUMMARY_PROMPT`）。

摘要消息：

```java
Msg.builder()
    .id(SUMMARY_MSG_NAME + ":" + UUID.nameUUIDFromBytes(content.getBytes(UTF_8)))
    .role(MsgRole.USER)
    .name(SUMMARY_MSG_NAME)          // "__compaction_summary__"
    .content(TextBlock.builder().text(content).build())
    .build();
```

- 有 offload 路径时，内容包含“完整历史已保存到 xxx.jsonl，可回读”的提示；
- 无路径时退化为 `Here is a summary of the conversation to date: ...`；
- 稳定 UUID 让重复压缩/重复 offload 幂等。

#### 5.1.9 链式摘要、幂等与失败语义

- **链式摘要**：上一次的 summary 消息会包含在 `summaryInput` 里，所以新摘要能继承旧摘要；但 `flushInput` 会过滤掉 `__compaction_summary__`，避免长期记忆被重复抽取。
- **幂等**：摘要消息 ID 由内容哈希决定，同一内容重复压缩不会产生不同 ID。
- **永久生效**：压缩结果会写回 `contextMutable()`，`saveStateToSession` 之后落进 `agent_state.json`；`.log.jsonl` 仍保留完整历史。
- **失败降级**：任何非中断异常都只导致“本轮不压缩”，不影响推理；offload 失败时摘要消息退化为无文件路径的简单形式。
- **触发频率**：压缩在每次推理前检查；压缩后 context 已降到保留预算附近，通常不会在紧接着的 tool 迭代里再次触发。

#### 5.1.10 Token 估算

`TokenCounterUtil` 不是 tokenizer，而是保守的字符估算：

```java
private static final double CHARS_PER_TOKEN = 2.5;
private static final int MESSAGE_OVERHEAD = 5;
private static final int TOOL_CALL_OVERHEAD = 10;
private static final int TOOL_RESULT_OVERHEAD = 8;

int tokens = MESSAGE_OVERHEAD;
tokens += ceil(role.name().length() / 2.5);
tokens += ceil(name.length() / 2.5);
// 每个内容块：
//   TextBlock / ThinkingBlock -> ceil(chars / 2.5)
//   ToolUseBlock -> 10 + name + id + JSON(input) + rawContent
//   ToolResultBlock -> 8 + name + id + 输出块
//   其他块（Image/Audio 等）-> 5
```

因此中英混排大约 2.5 字符/token；代码、JSON、中文占比较高的场景会低估，建议把 `reserved` 调大或显式设置 `triggerTokens`。

### 5.2 工具结果驱逐：控制上下文“宽度”

`ToolResultEvictionMiddleware` 与压缩正交：

- 单个 `ToolResultBlock` 文本超过 `80_000` 字符时，把全文写到 `large_tool_results/<agent>/<toolCallId>-<hash>`；
- 原消息替换为“头 2k + 尾 2k + 用 readFile 读全文”的占位符；
- **先改 canonical `AgentState.contextMutable()`，再改本次 `ReasoningInput`**，防止旧 hook 暂存原始结果导致持久化时漏清理；
- 被驱逐结果写 metadata 标记，避免后续递归驱逐；
- 默认排除 `read_file / write_file / edit_file / list_files / memory_search / memory_get / session_search`，Shell 输出不排除。

一句话区分：**Eviction 管“单条太宽”，Compaction 管“历史太长”。**

### 5.3 会话转录：`TranscriptMiddleware` + `SessionTree`

`TranscriptMiddleware.onAgent` 在每次调用结束后把 `state.getContext()` 交给 `SessionTranscriptWriter`，与压缩、长期记忆完全解耦（禁用 memory hook 也照常写）。

- 文件：
  - `agents/<agentId>/sessions/<sessionId>.jsonl` —— LLM 可见的（压缩后）上下文；
  - `agents/<agentId>/sessions/<sessionId>.log.jsonl` —— 完整历史，只追加不压缩。
- 每行一条 `SessionEntry`，通过 `id / parentId` 构成树；类型包括 `message / tool_use / tool_result / compaction / summary`；
- **幂等**：按 entry id 去重，已存在的不重复写；
- 工具调用/结果拆成结构化行，输入截断 500 字符、输出截断 1000 字符，并标记 `truncated` 与 `originalSize`；
- `SessionTree.flush` 同时写 context 与 log 两个文件，并异步镜像到远程 `TranscriptStore`。

这套 JSONL 主要供 `session_search` / `session_list` 回溯，**不参与 AgentState 的恢复**；恢复仍以 `agent_state.json` 为准。

### 5.4 长期记忆（边界之外）

- `MemoryFlushMiddleware`：call 结束 fire-and-forget 抽取记忆到 `memory/YYYY-MM-DD.md`，支持 `ALWAYS / NEVER / THROTTLED` 触发策略，同 key 队列串行；
- `MemoryMaintenanceMiddleware`：默认 30 分钟一次，归档旧 daily 文件、LLM 合并进 `MEMORY.md`、清理过期 session 日志（默认保留 180 天）；
- `WorkspaceContextMiddleware`：把 `MEMORY.md` 按 token 预算截断后注入系统提示。

---

## 6. 时序图：一次 `call` 的完整记忆生命周期

```mermaid
sequenceDiagram
    autonumber
    participant U as 调用方
    participant A as ReActAgent
    participant S as AgentStateStore
    participant M as 中间件链
    participant L as LLM
    participant T as 工具
    participant W as SessionTranscriptWriter

    U->>A: call(messages, userId, sessionId)
    A->>A: activateSlotForContext
    A->>S: getVersioned("agent_state")
    S-->>A: AgentState（含 context）
    A->>A: context.addAll(用户消息)

    A->>M: firePreReasoning(context)
    M->>M: truncateArgs 与 pruneToolResults
    alt 消息数 >= 50 或估算 token 超阈值
        M->>M: 计算安全 cutoff（不拆 tool_use 与 tool_result）
        M->>L: 摘要前缀
        L-->>M: 结构化摘要
        M->>M: context = 摘要消息 + 保留尾部
        M->>S: 持久化压缩后的状态
    end
    M->>M: ToolResultEviction（单条超过 80k 字符）
    M-->>A: 处理后的 ReasoningInput

    A->>L: system prompt + context
    L-->>A: assistant 消息 或 tool_call
    alt 存在 tool_call
        A->>T: 执行工具
        T-->>A: 工具结果
        A->>A: 结果 append 进 context
        A->>L: 下一轮推理（curIter + 1）
    end

    A->>S: saveIfVersion("agent_state")
    A->>W: appendMessages(context)
    W->>W: 写 .jsonl 与 .log.jsonl（按 id 幂等去重）
```

---

## 7. 默认参数速查

| 参数 | 默认值 | 说明 |
| --- | --- | --- |
| `triggerMessages` | `50` | 消息条数触发压缩；`0` 关闭 |
| `triggerTokens` | `0`（动态） | 动态 = `模型窗口 - reserved` |
| `reserved` | `20_000` | 预留给摘要提示与输出的 token |
| `keepTokens` | `-1`（动态） | `min(8k, max(2k, usable × 25%))` |
| `keepTokensMin / Max` | `2_000 / 8_000` | 动态保留预算上下界 |
| `keepMessages` | `20` | `keepTokens=0` 或模型不报窗口时使用 |
| `FALLBACK_TRIGGER_TOKENS` | `160_000` | 模型不上报窗口时的回退触发线 |
| `truncateArgs` | 关闭（`null`） | 开启后 25 条 / 40k token 触发，保留最近 20 条，单参数上限 2000 字符 |
| `prune` | 开启 | 保护最近 40k 工具输出，可裁剪量 ≥ 20k 才执行，预览 2000 字符 |
| token 估算 | `2.5 chars/token` | 另加消息 5、tool_call 10、tool_result 8 |
| `maxResultChars` | `80_000` | 单条工具结果驱逐阈值 |
| `previewChars` | `2_000` | 驱逐占位符头尾预览长度 |
| 驱逐目录 | `large_tool_results` | 相对 workspace |
| 摘要消息名 | `__compaction_summary__` | 稳定 UUID，幂等重建 |
| 转录截断 | 输入 500 / 输出 1000 字符 | 仅影响 JSONL 记录，不影响 context |
| 记忆维护间隔 | 30 分钟 | `MemoryMaintenanceMiddleware` |
| session 日志保留 | 180 天 | daily 文件 90 天归档 |

> 具体默认值以 `CompactionConfig`、`ToolResultEvictionConfig`、`MemoryConfig` 的当前版本为准。

---

## 8. 映射到本 Demo

`App.java`：

```java
HarnessAgent.builder()
    .name("note-taker")
    .agentId("note-taker")
    .workspace(Path.of(".agentscope/workspace"));
```

- 短期记忆状态文件：`~/.agentscope/state/note-taker/alice/demo-session/agent_state.json`（不在 workspace 下）；
- workspace 下是：`agents/note-taker/sessions/demo-session.jsonl`、`.log.jsonl`、`MEMORY.md`、`memory/`；
- 每轮 `call` 前从 `agent_state.json` 重新加载 context，结束后整体写回；
- 当消息数到 50 或估算 token 超过 `模型窗口 - 20k` 时触发压缩，`agent_state.json` 中的 context 会被替换为“一条摘要 + 尾部消息”。

---

## 9. 设计取舍与常见坑

1. **整份状态单 JSON 原子写**：实现简单、恢复一致，但 context 大时每次调用都要全量序列化；大规模场景应换分布式 store，并依赖 `saveIfVersion`。
2. **压缩阈值用字符估算**：对中英混排够用，但对代码/JSON 会低估 token，触发可能偏晚；调大 `reservedTokens` 可提前压缩。
3. **压缩不可逆**：原始内容只保证在 `.log.jsonl` 与“压缩前 offload”的 JSONL 中；若关闭 offload 且摘要丢信息，历史细节就真的丢了。
4. **同一 session 串行**：避免 context 竞争；跨 session 并行是 2.x 相比 1.x 单实例共享 `Memory` 的重要改进。
5. **不要依赖 `AgentState.summary`**：压缩摘要走“USER 消息 + 固定 name”，读源码时别被字段名误导。
6. **Transcript 不是恢复源**：它用于检索与审计；恢复永远以 `agent_state.json` 为准。

---

## 10. 源码索引

### core（`io.agentscope:agentscope-core:2.0.3`）

| 关注点 | 类 |
| --- | --- |
| 记忆本体 | `io.agentscope.core.state.AgentState` |
| 可持久化标记 | `io.agentscope.core.state.State` |
| 状态存储接口 | `io.agentscope.core.state.AgentStateStore` |
| 版本化返回值 | `io.agentscope.core.state.VersionedState` |
| CAS 冲突策略 | `io.agentscope.core.state.ConflictPolicy` |
| 默认文件存储 | `io.agentscope.core.state.JsonFileAgentStateStore` |
| 列表 hash 工具 | `io.agentscope.core.state.ListHashUtil` |
| 1.x 状态迁移 | `io.agentscope.core.state.LegacyStateLoader` |
| Agent 主循环 | `io.agentscope.core.ReActAgent` |
| 会话运行时上下文 | `io.agentscope.core.agent.RuntimeContext` |
| 废弃 Memory 兼容层 | `io.agentscope.core.memory.Memory` / `StateBackedMemory` / `InMemoryMemory` / `AgentStateMemoryView` |

### harness（`io.agentscope:agentscope-harness:2.0.3`）

| 关注点 | 类 |
| --- | --- |
| 中间件装配与默认值 | `io.agentscope.harness.agent.HarnessAgent` |
| 压缩入口 | `...harness.agent.middleware.CompactionMiddleware` |
| 压缩算法 | `...harness.agent.memory.compaction.ConversationCompactor` |
| 压缩参数 | `...harness.agent.memory.compaction.CompactionConfig` |
| 压缩前 offload / flush | `...harness.agent.memory.MemoryFlushManager` |
| token 估算 | `...harness.agent.memory.compaction.TokenCounterUtil` |
| 工具结果驱逐 | `...harness.agent.middleware.ToolResultEvictionMiddleware` / `ToolResultEvictionConfig` |
| 会话转录 | `...harness.agent.middleware.TranscriptMiddleware` / `...memory.session.SessionTranscriptWriter` / `SessionTree` / `SessionEntry` |
| 会话检索工具 | `...harness.agent.tool.SessionSearchTool` |
| 系统提示注入 | `...harness.agent.middleware.WorkspaceContextMiddleware` |
| 长期记忆 | `...harness.agent.middleware.MemoryFlushMiddleware` / `MemoryMaintenanceMiddleware` |

### 获取 sources

```bash
mvn dependency:get -Dartifact=io.agentscope:agentscope-core:2.0.3:jar:sources
mvn dependency:get -Dartifact=io.agentscope:agentscope-harness:2.0.3:jar:sources
```

随后在 `~/.m2/repository/io/agentscope/` 下解压对应 `-sources.jar` 即可阅读。

---

## 附：最小可用记忆心智模型

```
本轮对话        -> AgentState.context
下一次调用      -> agent_state.json 恢复 context
历史太长        -> 压缩为 1 条摘要 + 最近若干条消息
单条工具结果太大 -> 落盘 + 占位符
完整历史        -> sessions/*.jsonl（只读检索，不参与恢复）
跨会话知识      -> MEMORY.md（长期记忆，不属于短期记忆）
```
