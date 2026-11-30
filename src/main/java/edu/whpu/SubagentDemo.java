package edu.whpu;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.Model;
import io.agentscope.extensions.model.dashscope.DashScopeChatModel;
import io.agentscope.extensions.model.dashscope.EndpointType;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.middleware.SubagentEntry;
import io.agentscope.harness.agent.subagent.SubagentDeclaration;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * 子 Agent（subagent）最小示例。
 *
 * <p>核心约定：把子 agent 的 spec 写成 Markdown 放到工作区的 {@code subagents/} 目录下，
 * 文件名（去掉 .md）就是 agent_id。构建 HarnessAgent 时会自动扫描并注册，不需要任何显式注册代码。
 *
 * <pre>
 * .agentscope/workspace/subagents/reviewer.md   ->   agent_id = "reviewer"
 * </pre>
 *
 * <p>主 agent 在推理过程中会自己调用内置工具：
 * <pre>
 * agent_spawn(agent_id="reviewer", task="review 这次 PR 的所有改动")
 * </pre>
 *
 * <p>运行：
 * <pre>
 * mvn -q compile exec:java -Dexec.mainClass=edu.whpu.SubagentDemo
 * # 只验证 spec 是否被扫描到、不真正调用模型：
 * mvn -q compile exec:java -Dexec.mainClass=edu.whpu.SubagentDemo -Dexec.args=--list
 * </pre>
 */
public class SubagentDemo {

    /** 工作区根目录，subagents/ 就放在它下面（和按 user 划分的目录同级）。 */
    private static final Path WORKSPACE = Path.of(".agentscope/workspace");

    /**
     * 默认模型：走百炼公共域名 + 文本端点，最稳。
     * 想换 Kimi 见 {@link #kimiModel(String)}。
     */
    private static final String MODEL = "dashscope:qwen-plus";

    /** 主 agent 的提示词：告诉它什么活该外包给 reviewer。 */
    private static final String MAIN_PROMPT =
            """
            你是一个 Java 项目的开发助手，负责统筹任务。
            遇到代码评审、找代码问题、检查规范这类子任务时，不要自己硬做，
            调用 agent_spawn 把任务交给 reviewer 子 agent，然后基于它的结论给出最终答复。
            需要继续追问同一个子 agent 时用 agent_send；查看当前有哪些活跃子 agent 用 agent_list。
            """;

    public static void main(String[] args) {
        HarnessAgent.Builder builder = HarnessAgent.builder()
                .name("code-helper")
                .agentId("code-helper")
                .sysPrompt(MAIN_PROMPT)
                .model(qwen4MaxModel())
                .workspace(WORKSPACE);

        // 仅仅是"验货"：把 workspace/subagents/*.md 解析结果打印出来，确认 reviewer 已被识别。
        // 这一步不影响任何行为，正式的调用链里由 HarnessAgent.build() 自动完成注册。
        List<SubagentEntry> entries = builder.buildSubagentEntries(WORKSPACE);
        System.out.println("可用子 agent（含内置 general-purpose）：");
        entries.forEach(e -> System.out.printf("  - %s : %s%n", e.name(), e.description()));

        if (args.length > 0 && "--list".equals(args[0])) {
            System.out.println("\n--list 模式：只做加载校验，不调用模型。");
            return;
        }

        try (HarnessAgent agent = builder.build()) {
            RuntimeContext ctx = RuntimeContext.builder()
                    .userId("alice")
                    .sessionId("subagent-demo")
                    .build();

            Msg reply = agent.call(
                            new UserMessage(
                                    """
                                    请review D:\\workspace\\java_projects\\pe_projects\\fmk-redis-manager\\fmk-redis-manager-provider\\src\\main\\java\\com\\ycfm\\RedisManagerApplication.java
                                    这个类的代码是否有问题
                                    """),
                            ctx)
                    .block();

            System.out.println("\n===== 主 agent 最终答复 =====");
            System.out.println(reply.getTextContent());
        }
    }

    /**
     * qwen4-max 是多模态模型（文本 / 图像 / 视频输入），百炼原生 API 只接受
     * {@code /api/v1/services/aigc/multimodal-generation/generation} 这个端点；
     * 用 text-generation 端点会返回 {@code 400 InvalidParameter: url error}。
     *
     * <p>而 2.0.3 的 {@code dashscope:} 快捷写法走的是
     * {@code DashScopeHttpClient.isMultimodalModel()} 自动判定，它的前缀白名单只写到
     * qwen3.5/3.6/3.7/3.8，{@code qwen4-max} 匹配不上，会被误判成纯文本模型。
     * 所以这里必须显式指定 {@link EndpointType#MULTIMODAL}。
     */
    private static Model qwen4MaxModel() {
        return DashScopeChatModel.builder()
                .apiKey(System.getenv("DASHSCOPE_API_KEY"))
                .modelName("qwen4-max")
                .endpointType(EndpointType.MULTIMODAL)
                .stream(true)
                .build();
    }

    /**
     * 想在百炼上用 Kimi：kimi-k3 属于多模态模型，原生 API 要求走
     * {@code https://{WorkspaceId}.{region}.maas.aliyuncs.com} 这个业务空间专属域名。
     * 用公共域名 {@code dashscope.aliyuncs.com} 会返回
     * {@code 400 InvalidParameter: url error, please check url}。
     *
     * <p>用法：把 main / buildWithInlineSubagent 里的 {@code .model(MODEL)} 换成
     * {@code .model(kimiModel("你的百炼业务空间ID"))}。业务空间 ID 在百炼控制台首页右上角。
     *
     * <p>注意 kimi-k3 是纯思考模型，不支持 {@code thinking_budget}，也无法关闭思考过程。
     */
    @SuppressWarnings("unused")
    private static Model kimiModel(String workspaceId) {
        return DashScopeChatModel.builder()
                .apiKey(System.getenv("DASHSCOPE_API_KEY"))
                .modelName("kimi-k3")
                .baseUrl("https://" + workspaceId + ".cn-beijing.maas.aliyuncs.com")
                .endpointType(EndpointType.MULTIMODAL)
                .stream(true)
                .build();
    }

    /**
     * 另一种写法：不落 md 文件，直接在代码里声明子 agent。
     * 适合 spec 需要动态拼装（比如按租户切换模型 / 工具白名单）的场景；
     * 一般情况优先用 subagents/*.md，改提示词不用重新编译。
     */
    @SuppressWarnings("unused")
    private static HarnessAgent buildWithInlineSubagent() {
        SubagentDeclaration reviewer = SubagentDeclaration.builder()
                .name("reviewer")
                .description("代码审查专家。当用户需要 review PR、找代码问题、检查代码规范时使用。")
                .inlineAgentsBody(
                        """
                        你是一个专注代码评审的子 agent。
                        1. 先用 read_file / grep_files 收集上下文
                        2. 给出按文件 / 行号的具体建议
                        3. 末尾给一个 1-5 的总体评分
                        """)
                .tools(List.of("read_file", "grep_files", "glob_files"))
                .maxIters(12)
                .build();

        return HarnessAgent.builder()
                .name("code-helper")
                .agentId("code-helper")
                .sysPrompt(MAIN_PROMPT)
                .model(MODEL)
                .workspace(WORKSPACE)
                .subagent(reviewer) // 等价于在工作区放一个 subagents/reviewer.md
                .build();
    }

    /** 额外说明：如果用沙箱 / 远程文件系统，subagents 目录也可以按用户命名空间隔离。 */
    @SuppressWarnings("unused")
    private static void printLayoutHint() {
        System.out.println("共享（所有 user 可见）: " + WORKSPACE.resolve("subagents") + " -> "
                + Files.isDirectory(WORKSPACE.resolve("subagents")));
        System.out.println("按用户隔离（运行时动态加载）: " + WORKSPACE.resolve("<userId>/subagents"));
    }
}
