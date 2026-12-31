package imsng.player_to_player.group;

import com.mojang.brigadier.ParseResults;
import com.mojang.brigadier.context.CommandContextBuilder;
import com.mojang.brigadier.context.ParsedArgument;
import com.mojang.brigadier.context.ParsedCommandNode;
import com.mojang.brigadier.tree.ArgumentCommandNode;
import com.mojang.brigadier.tree.CommandNode;
import com.mojang.brigadier.tree.LiteralCommandNode;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.DimensionArgument;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.commands.arguments.coordinates.BlockPosArgument;
import net.minecraft.commands.arguments.coordinates.ColumnPosArgument;
import net.minecraft.commands.arguments.coordinates.Coordinates;
import net.minecraft.commands.arguments.coordinates.Vec2Argument;
import net.minecraft.commands.arguments.coordinates.Vec3Argument;
import net.minecraft.commands.arguments.selector.EntitySelector;
import imsng.player_to_player.registry.ChunkKey;
import net.minecraft.core.BlockPos;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 指令分类（主/副客户端与物理服务端<b>共用</b>）：一条指令是否引用"执行上下文"，
 * 以及它引用了哪些方块坐标。这是 2026-10-15 定稿口径里两条守则的判定核心。
 *
 * <h2>形状规则（决策 2）</h2>
 * 凡引用原始执行上下文的指令 —— 未经重新绑定的 {@code @s}、{@code @p}/{@code @r}、相对/局部坐标
 * （{@code ~}/{@code ^}）、以及<b>缺省位置或缺省目标</b>（如 {@code /summon zombie}、
 * {@code /gamemode creative}、裸 {@code /kill} —— 目标默认就是执行者本人）——
 * <b>只在发起组执行</b>，且指令源用发起玩家实体，原版语义（谁执行、以谁为中心）完整保留。
 * 其余指令在所有组各执行一次（用户口径："一条指令的语义 = 全网各执行一次"）。
 *
 * <h2>归属预检（决策 1，挂死守则）</h2>
 * 方块类指令携带的坐标参数被解析成方块坐标交给调用方查区块注册表：
 * <b>只有真正持有这些区块的组</b>才执行，其余组直接跳过。理由是实测的挂死机制 ——
 * 被接管的集成服务端里 {@code Level.getBlockState} 等路径会在主线程
 * {@code managedBlock + join} 等待区块加载，而<b>本组不持有、被其他组占用</b>的区块
 * 其加载 future 永远悬置（门控无限重试）⇒ 主线程<b>永久忙等</b>（集成服没有 watchdog）。
 * 组内玩家视野里的区块本来就有 PLAYER 票（原版照常加），所以"执行到别人的区块"
 * 不是理论情形，而是随时可复现的冻结。
 *
 * <h2>判定来源：解析树，不维护指令表</h2>
 * 判定完全从 Brigadier 解析结果自动得出（用户口径"不用维护白名单"）：
 * <ul>
 *   <li>坐标参数：{@code Coordinates} 的 {@code isXRelative/isYRelative/isZRelative}
 *       （{@code ~} 与 {@code ^} 两种形式都为 true，已用 javap 核实）→ 上下文；</li>
 *   <li>选择器参数：按原版解析结果判定空间约束、结果上限与执行实体。
 *       {@code execute as} 改变后续的实体，{@code at} 只改变位置、朝向和维度。
 *       具名玩家与不依赖源、无数量限制的 {@code @a}/{@code @e} 可交各组分别解析；</li>
 *   <li>缺省参数：解析路径的末节点挂着<b>未被消费</b>的位置类/实体类参数
 *       ⇒ 该指令会用执行者自己的位置或实体（如 {@code /summon zombie}、
 *       {@code /gamemode creative}）→ 上下文；</li>
 *   <li>维度重定向（{@code /execute in <维度> …}）：绝对坐标属于哪个维度无法从
 *       本地解析判定 → 一律按上下文处理（保守）。</li>
 * </ul>
 *
 * <h2>线程与调用面</h2>
 * 纯函数、无状态、无阻塞；服务端在 Netty/io 线程用物理服解析器调用，接收端在
 * 集成服主线程用自己的解析器调用。两侧的解析树必须来自同一套指令注册
 * （模组环境同步保证），判定结论因此一致。
 */
public final class CommandRouting {

    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("player_to_player/command-routing");

    /** 函数名参数节点（/function、/schedule function、/execute if function 共用此名）。 */
    private static final String FUNCTION_NODE = "function";

    /** /particle 的偏移量参数名（不是世界坐标）。 */
    private static final String DELTA_NODE = "delta";

    /** 原版不公开排序器。仅位置排序还需要读选择器原文，选项等号两侧允许空白。 */
    private static final Pattern POSITION_ORDER = Pattern.compile(
            "(?:\\[|,)\\s*sort\\s*=\\s*(?:nearest|furthest)\\s*(?=,|\\])");

    /** 分类结果：是否引用执行上下文；引用的绝对方块坐标（可能为空）。 */
    public record Analysis(boolean contextBound, List<BlockPos> blockPositions) {

        /** 无坐标、不引用上下文的常量（入口异常时的保守回退）。 */
        static final Analysis BROADCAST = new Analysis(false, List.of());

        /**
         * 引用的方块坐标所覆盖的<b>区块范围</b>（含两端）；无坐标返回 null。
         * <p>
         * 为什么看范围而不是逐点：{@code /fill}、{@code /clone} 只声明角点，
         * <b>内部方块不属于任何实参</b>，而执行时会逐个遍历 —— 只查角点会漏掉
         * "角点在本组、内部在他组"的形态，那正是主线程永久忙等的最短路径。
         * 保守取所有实参坐标的包围盒，宁可多拒（失败方向是"不执行"）也不放过。
         */
        public ChunkRange chunkRange() {
            if (blockPositions.isEmpty()) {
                return null;
            }
            int minX = Integer.MAX_VALUE;
            int minZ = Integer.MAX_VALUE;
            int maxX = Integer.MIN_VALUE;
            int maxZ = Integer.MIN_VALUE;
            for (BlockPos pos : blockPositions) {
                int x = pos.getX() >> 4;
                int z = pos.getZ() >> 4;
                minX = Math.min(minX, x);
                minZ = Math.min(minZ, z);
                maxX = Math.max(maxX, x);
                maxZ = Math.max(maxZ, z);
            }
            return new ChunkRange(minX, minZ, maxX, maxZ);
        }
    }

    /** 区块范围（含两端，单位=区块坐标）。 */
    public record ChunkRange(int minX, int minZ, int maxX, int maxZ) {

        /** 范围内区块数（长方体展开）。 */
        public long count() {
            return (long) (maxX - minX + 1) * (maxZ - minZ + 1);
        }
    }

    /**
     * 单条指令允许覆盖的区块数上限（超出即拒绝执行）。
     * <p>
     * 防的是"用一个巨大的包围盒指令把预检变成 DoS"（{@code /fill 0 0 0 100000 100 100000}
     * 之类的形态原版自己也会因方块数上限拒绝，但预检发生在原版之前）。
     * 8192 个区块 ≈ 90×90 区块，远超正常玩法（原版 /fill 上限 32768 方块 ≈ 32 区块），
     * 不会误伤任何合理指令。
     */
    public static final long MAX_ROUTING_CHUNKS = 8192L;

    private CommandRouting() {
    }

    // ------------------------------------------------------ 归属复核（接收端用，纯函数）

    /**
     * 解析转发帧的 {@code ownedChunks} 字段（服务端核过的"持有区块"清单）。
     * <p>
     * 入站数据不可信：字段缺失/不是数组/条目非法一律跳过（跳过不等于放行 ——
     * 有问题的条目本身就不构成"需要复核的持有区块"）。
     *
     * @return 可复核的区块键列表（可能为空）
     */
    public static List<ChunkKey> parseChunkKeys(com.google.gson.JsonElement raw) {
        if (raw == null || !raw.isJsonArray()) {
            return List.of();
        }
        List<ChunkKey> keys = new ArrayList<>();
        for (com.google.gson.JsonElement element : raw.getAsJsonArray()) {
            if (!element.isJsonPrimitive()) {
                continue;
            }
            try {
                keys.add(ChunkKey.parse(element.getAsString()));
            } catch (RuntimeException e) {
                // 非法键跳过
            }
        }
        return List.copyOf(keys);
    }

    /**
     * 接收端归属复核：服务端核过的持有区块必须<b>仍然</b>由本组持有。
     * <p>
     * 复核的是"服务端预检 → 实际执行"之间的归属变化（合并/分离/退出事务期间会发生）。
     * 不通过则调用方<b>不执行</b>：集成服主线程一旦碰触"本组不持有"的区块，加载
     * future 会永远悬置，主线程在 {@code managedBlock + join} 里永久忙等。
     *
     * @param keys    服务端核过的持有区块
     * @param claimed 本组是否仍持有该区块
     * @return null = 放行；否则为拒绝文案
     */
    public static String verifyOwnedChunks(List<ChunkKey> keys,
                                           java.util.function.Predicate<ChunkKey> claimed) {
        if (keys == null || keys.isEmpty()) {
            return null; // 无坐标指令，或"无人持有 → 发起组按需申请"：无需复核
        }
        for (ChunkKey key : keys) {
            if (!claimed.test(key)) {
                return "目标区块当前不由本组持有（" + key.x() + "," + key.z() + "），已跳过执行";
            }
        }
        return null;
    }

    /**
     * 分类一条已解析的指令。
     *
     * @param parse 解析结果；为 null 时返回"不引用上下文、无坐标"（调用方按广播处理）
     */
    public static Analysis analyze(ParseResults<CommandSourceStack> parse) {
        if (parse == null || parse.getContext() == null) {
            return Analysis.BROADCAST;
        }
        boolean contextBound = false;
        boolean selfRebound = false;
        boolean usesReboundSelf = false;
        List<BlockPos> positions = new ArrayList<>(2);
        try {
            String input = parse.getReader() != null ? parse.getReader().getString() : "";
            CommandSourceStack source = parse.getContext().getSource();
            // 逐层走上下文链：/execute … run <子指令> 的内层参数在子上下文里
            for (CommandContextBuilder<CommandSourceStack> builder = parse.getContext();
                 builder != null; builder = builder.getChild()) {
                Map<String, ParsedArgument<CommandSourceStack, ?>> arguments =
                        builder.getArguments();
                for (ParsedCommandNode<CommandSourceStack> parsed : builder.getNodes()) {
                    // 函数名节点：/function 是**字面量**节点（名 "function"），
                    // /schedule function 与 /execute if function 是**参数**节点（同名），
                    // 两者都要在"只看参数节点"的过滤之前判
                    if (FUNCTION_NODE.equals(parsed.getNode().getName())) {
                        // 函数体是黑盒：广播给其他组时它们会用"出生点 + entity=null"的
                        // 虚拟源执行函数体，里面的 ~/^/@s 全落错地方（等于在他组出生点
                        // 复刻一遍建筑），绝对坐标写入还绕过归属预检。黑盒形态"只在一处
                        // 执行"是唯一安全的语义 —— 要跨组分发需要另立子系统。
                        contextBound = true;
                        continue;
                    }
                    if (!(parsed.getNode() instanceof ArgumentCommandNode<?, ?> node)) {
                        continue;
                    }
                    if (node.getType() instanceof DimensionArgument) {
                        contextBound = true; // 维度重定向：坐标归属不可本地判定
                        continue;
                    }
                    ParsedArgument<CommandSourceStack, ?> argument =
                            arguments.get(node.getName());
                    if (argument == null) {
                        continue; // 该参数没有实参（可选未给）
                    }
                    if (DELTA_NODE.equals(node.getName())) {
                        // /particle 的 delta 是偏移量而不是世界坐标（javap 核实它也是
                        // Vec3Argument）：并入包围盒会把盒拉向原点，造成"合法指令被拒"
                        // 或"路由到 delta 所在区块的持有组、粒子根本不在那儿出现"
                        continue;
                    }
                    Object value = argument.getResult();
                    if (value instanceof Coordinates coordinates) {
                        if (isRelativeCoordinates(node.getType(), coordinates)) {
                            contextBound = true; // ~ 或 ^：以执行者位置/朝向为原点
                        }
                        if (isPositionKind(node.getType()) && source != null) {
                            // 位置类实参一律结算为方块坐标：绝对坐标与执行者无关；
                            // 相对/局部坐标用**发起者上报的位置与朝向**解析（服务端构造的
                            // 解析源就锚在那里）—— 这样"包围盒"对 /execute positioned
                            // 里包着的绝对坐标、以及 ~ ~ ~ 形态都成立，越界才能被拦下。
                            positions.add(coordinates.getBlockPos(source));
                        }
                        // 其余（旋转类：RotationArgument 的朝向、绝对旋转）与位置无关，忽略
                    } else if (value instanceof EntitySelector selector) {
                        if (selector.isSelfSelector() && selfRebound && !selector.isWorldLimited()) {
                            // 只消除这个 @s 对发起者身份的依赖。前面的 @p、距离条件等仍有效，
                            // 尤其不能把 as @s 自己的目标当成已经由本次 as 选出的实体。
                            usesReboundSelf = true;
                        } else if (isContextSelector(selector, rangeText(input, argument))) {
                            contextBound = true;
                        }
                    }
                }
                contextBound |= hasDefaultedContextArgument(builder);
                selfRebound |= rebindsSelf(builder);
            }
        } catch (RuntimeException e) {
            // 分类失败绝不能影响指令本身的执行：保守按"上下文指令"处理（只落发起组）。
            // 但要留下痕迹 —— 静默的保守回退在实机上无从排查（比如把该广播的指令
            // 一直只落在发起组），这里的日志是唯一的信号。
            LOGGER.warn("指令分类失败，按上下文指令保守处理: {}",
                    parse.getReader() != null ? parse.getReader().getString() : "?", e);
            return new Analysis(true, List.of());
        }
        // 带坐标的命令仍沿用原来的归属预检。执行实体与区块持有者可能不同，
        // 不能因为 @s 已重新绑定就把执行交给没有该实体的组，或跨维度写入。
        return new Analysis(contextBound || (usesReboundSelf && !positions.isEmpty()), List.copyOf(positions));
    }

    /**
     * 该实参是否为相对/局部坐标（{@code ~}/{@code ^}，两种形式在 Coordinates 上都为 relative）。
     * <p>
     * <b>必须按参数类型的维度来判</b>：{@link ColumnPosArgument}（{@code /forceload}）与
     * {@link Vec2Argument}（{@code /spreadplayers} 的中心）只携带 X/Z，它们的
     * {@code isYRelative()} 恒为 true（Y 槽位天然缺省，已实测）—— 若一律按
     * "任一维相对即上下文"处理，这两类指令会被误判成"引用执行上下文"而只留在发起组：
     * {@code /forceload add <from>} 会在发起组设票据却加载不出别人持有的区块（静默失效）。
     */
    private static boolean isRelativeCoordinates(Object type, Coordinates coordinates) {
        if (coordinates.isXRelative() || coordinates.isZRelative()) {
            return true;
        }
        if (type instanceof Vec3Argument || type instanceof BlockPosArgument) {
            return coordinates.isYRelative();
        }
        return false; // ColumnPosArgument / Vec2Argument：Y 不参与语义
    }

    /**
     * 位置类参数类型（它们的绝对形态可以直接结算为方块坐标）。
     * <p>
     * {@link Vec2Argument} 也计入：{@code /spreadplayers <center> …} 的中心是 XZ 坐标
     * （把"散点区域"当成无坐标指令广播给所有组，会让每个组在别人领地里取样读方块 →
     * 主线程永久忙等）。注意原版的<b>旋转</b>用的是 {@link RotationArgument}（已 javap
     * 核实 {@code /tp} 的 rotation 是 RotationArgument），不会被这里捞进来。
     */
    private static boolean isPositionKind(Object type) {
        return type instanceof Vec3Argument || type instanceof BlockPosArgument
                || type instanceof ColumnPosArgument || type instanceof Vec2Argument;
    }

    /** 只识别 execute 的直接 as 分支。positioned as 和 rotated as 都不改变执行者。 */
    private static boolean rebindsSelf(CommandContextBuilder<CommandSourceStack> builder) {
        var nodes = builder.getNodes();
        // 第一个分支有 [execute, as, targets] 三个节点，重定向回 execute 后只剩 [as, targets]。
        int offset = "execute".equals(builder.getRootNode().getName()) ? 0 : 1;
        return nodes.size() == offset + 2 && (offset == 0 || "execute".equals(nodes.get(0).getNode().getName()))
                && nodes.get(offset).getNode() instanceof LiteralCommandNode<?> literal
                && "as".equals(literal.getLiteral())
                && nodes.get(offset + 1).getNode() instanceof ArgumentCommandNode<?, ?> targets
                && targets.getType() instanceof EntityArgument;
    }

    /** 空间条件和有限结果集只能留在发起组，避免以各组出生点为中心，或重复应用 limit。 */
    private static boolean isContextSelector(EntitySelector selector, String text) {
        if (selector.isSelfSelector() || selector.isWorldLimited()) return true;
        // 名字和 UUID 也至多返回一个实体，但同一目标只会在所属组匹配，不是选择器限额。
        if (!selector.usesSelector()) return false;
        if (selector.getMaxResults() != EntitySelector.INFINITE || text == null) return true;
        if (text.startsWith("@p") || text.startsWith("@r")) return true;
        if (!text.contains("sort")) return false;
        // 名字和 NBT 字符串同样可以包含逗号、方括号或 sort=nearest。只在引号外匹配
        // 排序选项，跳过转义引号，避免二次运行原版或第三方选择器的解析回调。
        var order = POSITION_ORDER.matcher(text);
        char quote = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quote != 0) {
                if (c == '\\') ++i;
                else if (c == quote) quote = 0;
            } else if (c == '"' || c == '\'') {
                quote = c;
            } else if ((c == '[' || c == ',') && order.region(i, text.length()).lookingAt()) {
                return true;
            }
        }
        return false;
    }

    /**
     * 末节点是否存在<b>未被消费</b>的位置类/实体类子参数。
     * <p>
     * 命中即"该指令会使用执行者自己的位置或实体"：例如 {@code /summon zombie}
     * （可选 [pos] 未给 → 用源位置）、{@code /gamemode creative}（可选 [target] 未给
     * → 目标是执行者本人）、裸 {@code /kill}、{@code /clear}、{@code /tp Bob}
     * （未给 destination → 传送到执行者身边）。这些在别的组里会静默落到该组出生点
     * 或选中别人，所以必须只留在发起组。
     */
    private static boolean hasDefaultedContextArgument(
            CommandContextBuilder<CommandSourceStack> builder) {
        List<ParsedCommandNode<CommandSourceStack>> nodes = builder.getNodes();
        if (nodes.isEmpty()) {
            return false;
        }
        CommandNode<CommandSourceStack> leaf = nodes.get(nodes.size() - 1).getNode();
        for (CommandNode<CommandSourceStack> child : leaf.getChildren()) {
            if (!(child instanceof ArgumentCommandNode<?, ?> argument)) {
                continue;
            }
            if (builder.getArguments().containsKey(child.getName())) {
                continue; // 已给实参：位置/目标由实参决定，另行判定
            }
            if (!isDefaultableContextKind(argument.getType())) {
                continue;
            }
            if (isDefaultedFromSibling(builder, argument.getType())) {
                continue; // 缺省值取自同指令的另一个同类型实参（如 /forceload add <from> 的 to=from）
            }
            return true;
        }
        return false;
    }

    /**
     * 该缺省参数是否"由同指令的另一个同类型实参补齐"（与执行者位置无关）。
     * <p>
     * 典型：{@code /forceload add <from> [<to>]} —— 只给 from 时 to 取 from
     * （javap 核实的原版实现），末节点的 to 子参数未被消费。若按"缺省位置=执行者位置"
     * 处理，这条指令会只留在发起组：发起组设了票据却认领不到别人持有的区块，
     * 区块永远加载不出来（且仍回原版"Added N chunk(s)"，静默失效）。
     */
    private static boolean isDefaultedFromSibling(
            CommandContextBuilder<CommandSourceStack> builder, Object childType) {
        Class<?> childClass = childType.getClass();
        for (ParsedCommandNode<CommandSourceStack> parsed : builder.getNodes()) {
            if (!(parsed.getNode() instanceof ArgumentCommandNode<?, ?> node)) {
                continue;
            }
            if (node.getType().getClass() != childClass) {
                continue;
            }
            // 同类型实参已给 ⇒ 缺省值按"取该实参"处理（位置仍由它决定，另行提取坐标）。
            // 只认同类型：/spawnpoint <targets> [<pos>] 这种"缺省位置真的取执行者位置"
            // 的形态不会被误放行（targets 是 EntityArgument，与 pos 的 Vec3Argument 不同类）。
            if (builder.getArguments().containsKey(node.getName())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 可以"缺省"为执行上下文的参数类型：位置类（缺省 → 用执行者位置）与实体类
     * （缺省 → 就是执行者本人）。
     * <p>
     * 刻意<b>不含</b>旋转类（{@code RotationArgument}/{@code Vec2Argument}）：
     * 缺省旋转只影响"朝向"这一细节（{@code /tp Alice 1 2 3} 的朝向继承执行者），
     * 把它算成上下文会让"给别的组的玩家设定绝对落点"这类指令完全不可用，
     * 代价明显大于收益。
     */
    private static boolean isDefaultableContextKind(Object type) {
        return isPositionKind(type) || type instanceof EntityArgument;
    }

    /** 取实参原文（选择器原文判定用）。 */
    private static String rangeText(String input, ParsedArgument<CommandSourceStack, ?> argument) {
        var range = argument.getRange();
        if (range == null || range.isEmpty() || input.isEmpty()) {
            return null;
        }
        int start = Math.max(0, range.getStart());
        int end = Math.min(input.length(), range.getEnd());
        return start >= end ? null : input.substring(start, end);
    }
}
