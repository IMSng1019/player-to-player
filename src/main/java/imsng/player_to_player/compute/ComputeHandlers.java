package imsng.player_to_player.compute;

import imsng.player_to_player.netproto.HandlerRegistry;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.util.JsonUtil;

import java.util.UUID;

/**
 * 算力子系统的控制协议消息处理器（服务端侧）。
 * <p>
 * 规范出处：player_to_player-prompt.txt "玩家加入世界：玩家向服务端给出算力能力"；
 * 协议约定：COMPUTE_REPORT 的 JSON = {@code clientId} + {@link ComputeScore#toJson()} 平铺
 * （即 cpuModel / singleCoreScore / source / freeMemoryBytes / totalMemoryBytes
 * / localSingleCoreScore / geekbenchSingleCoreScore / geekbenchVersion 与 clientId 同级）。
 * <p>
 * 新旧字段并存是刻意的：{@code singleCoreScore} 恒等于 {@link ComputeScore#rankScore()}
 * （当前排序键），因此未升级的节点按老字段排序也能得到与新版一致的结论；新节点优先读
 * {@code localSingleCoreScore}（本地微基准分，唯一可横向比较的量）与
 * {@code geekbenchSingleCoreScore}/{@code geekbenchVersion}（仅参考），
 * 缺失即按 0 / "unknown" 处理，见 {@link ComputeScore#fromJson}。
 * <p>
 * <b>线程模型</b>：handler 在 Netty 事件循环上执行 —— 只做 JSON 解析与
 * ConcurrentHashMap 写入（{@link ComputeTable#report}），均为非阻塞轻量操作，
 * 无需转线程池。
 */
public final class ComputeHandlers {

    private ComputeHandlers() {
    }

    /**
     * 把算力上报处理器注册到分发表（服务端 ControlServer 启动时调用）。
     *
     * @param reg   处理器注册表（ControlServer）
     * @param table 服务端算力表
     */
    public static void register(HandlerRegistry reg, ComputeTable table) {
        register(reg, table, (peer, load) -> null);
    }

    public static void register(HandlerRegistry reg, ComputeTable table,
                                java.util.function.BiFunction<UUID, RuntimeLoad, com.google.gson.JsonObject> standby) {
        reg.on(MessageType.COMPUTE_REPORT, (connection, message) -> {
            // 入站数据不可信：clientId 缺失或非法 UUID 一律丢弃并记日志，绝不抛异常打崩事件循环
            String rawClientId = JsonUtil.getString(message.json(), "clientId", null);
            UUID clientId = parseUuid(rawClientId);
            // 上报只能影响当前连接自身，旧 HELLO 被替换后即使 UUID 一样也不得覆盖新样本。
            if (clientId == null || !clientId.equals(connection.peerId())) return;
            var json = message.json();
            ComputeScore score = ComputeScore.fromJson(json);
            RuntimeLoad load = json.has("load") && json.get("load").isJsonObject()
                    ? RuntimeLoad.parse(json.getAsJsonObject("load")) : null;
            boolean accepted = imsng.player_to_player.server.HelloHandler.withCurrentSession(connection, () -> {
                table.update(clientId, score, load);
                return true;
            });
            if (accepted && message.hasRid()) {
                var ack = new com.google.gson.JsonObject();
                ack.addProperty("accepted", true);
                var plan = standby.apply(clientId, load);
                if (plan != null) ack.add("standby", plan);
                connection.send(message.reply(MessageType.COMPUTE_REPORT, ack, null));
            }
        });
    }

    /** 防御性 UUID 解析：null / 格式非法返回 null 而非抛异常。 */
    private static UUID parseUuid(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
