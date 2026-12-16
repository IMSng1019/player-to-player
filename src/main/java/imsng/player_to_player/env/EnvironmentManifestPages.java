package imsng.player_to_player.env;

import com.google.gson.JsonObject;
import imsng.player_to_player.netproto.Protocol;
import imsng.player_to_player.util.JsonUtil;

import java.io.IOException;
import java.util.*;
import java.util.regex.Pattern;

/**
 * 文件和空目录分别按路径排序，先发文件再发目录。偏移按这两段序列中的条目数计算。
 * 版本、角色摘要和总数在整轮中不变，每页都有自己的请求编号。不需要在中心维护
 * 每个连接的游标；客户端下载中断不遗留服务端会话，也不能用下一个快照填补上一页。
 */
final class EnvironmentManifestPages {
    private static final int MAX_ITEMS = 4096;
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");

    private final EnvironmentManifest view;
    private final List<String> paths;

    EnvironmentManifestPages(EnvironmentManifest view) {
        this.view = view;
        var names = new ArrayList<>(view.files().keySet());
        names.addAll(view.emptyDirectories());
        paths = names;
    }

    /** 索引按角色共享，连续翻页不从头重复过滤或计算全局摘要。 */
    static final class Cache {
        private record Key(String id, ModPrefixResolver.Target target) { }
        private final Map<Key, EnvironmentManifestPages> views = new LinkedHashMap<>(8, 0.75f, true);

        synchronized EnvironmentManifestPages get(EnvironmentSnapshot snapshot, ModPrefixResolver.Target target) {
            var key = new Key(snapshot.snapshotId(), target);
            var cached = views.get(key);
            if (cached == null) {
                cached = new EnvironmentManifestPages(EnvSyncServerHandlers.filterForTarget(snapshot.manifest(), target));
                // 常用的准入版/在线预取版各含主、副、中转三种视图。旧索引可随时重新生成。
                if (views.size() >= 6) views.remove(views.keySet().iterator().next());
                views.put(key, cached);
            }
            return cached;
        }
    }

    JsonObject page(String snapshotId, int offset) throws IOException {
        if (offset < 0 || (offset >= paths.size() && offset != 0)) throw new IOException("清单偏移超出范围");
        var files = new LinkedHashMap<String, EnvironmentManifest.Entry>();
        var directories = new LinkedHashSet<String>();
        // JSON 最坏情况每个 UTF-16 码元转义为六个 ASCII 字节；固定开销含摘要、长度和标点。
        // 预留至少半帧给信封和编解码器，长路径也不会突破单帧上限。
        long remaining = Protocol.MAX_FRAME_BYTES / 2L;
        for (int i = offset; i < paths.size() && i - offset < MAX_ITEMS; i++) {
            String path = paths.get(i);
            remaining -= 6L * path.length() + 192;
            if (remaining < 0) {
                if (i == offset) throw new IOException("清单单条路径超过帧限制");
                break;
            }
            if (i < view.files().size()) files.put(path, view.files().get(path));
            else directories.add(path);
        }
        JsonObject out = new JsonObject();
        out.addProperty("snapshotId", snapshotId);
        out.addProperty("globalHash", snapshotId);
        out.addProperty("filteredHash", view.globalHash());
        out.addProperty("offset", offset);
        out.addProperty("total", paths.size());
        out.add("manifest", EnvironmentManifest.encode(files, directories));
        return out;
    }

    /** 每次请求独享，直到页序列和完整摘要均通过校验才对安装事务可见。 */
    static final class Reader {
        private final Map<String, EnvironmentManifest.Entry> files = new TreeMap<>();
        private final Set<String> directories = new TreeSet<>();
        private final EnvironmentPathPolicy policy;
        private String id;
        private String hash;
        private int total = -1;

        Reader(EnvironmentPathPolicy policy, String expectedId) {
            this.policy = policy;
            id = expectedId;
        }

        String snapshotId() { return id; }
        int offset() { return Math.addExact(files.size(), directories.size()); }

        boolean accept(JsonObject message) throws IOException {
            try {
                String received = JsonUtil.getString(message, "snapshotId", "");
                String digest = JsonUtil.getString(message, "filteredHash", "");
                if (received.isBlank() || (id != null && !id.equals(received))
                        || !received.equals(JsonUtil.getString(message, "globalHash", received))
                        || !SHA256.matcher(digest).matches() || (hash != null && !hash.equals(digest)))
                    throw new IOException("清单分页期间快照或摘要不一致");
                id = received;
                hash = digest;
                var json = message.getAsJsonObject("manifest");
                if (json == null || !json.has("files") || !json.get("files").isJsonObject())
                    throw new IOException("服务端清单缺少 files 对象");
                int count = json.getAsJsonObject("files").size();
                if (json.has("emptyDirectories")) count = Math.addExact(count, json.getAsJsonArray("emptyDirectories").size());
                // 无分页字段的完整单页仍用于离线环境及旧的本地连接实现，严禁中途降级。
                boolean paged = message.has("offset") || message.has("total");
                int from = paged ? number(message, "offset") : 0;
                int size = paged ? number(message, "total") : count;
                if (from != offset() || size < 0 || (total >= 0 && total != size)
                        || count > size - from || (count == 0 && size != 0) || (paged && count > MAX_ITEMS))
                    throw new IOException("服务端清单页码、长度或总数不一致");
                total = size;
                var part = EnvironmentManifest.fromJson(json);
                for (var entry : part.files().entrySet()) {
                    String path = entry.getKey();
                    EnvironmentDirectoryTransaction.validateRelativePath(path);
                    if (!directories.isEmpty() || !policy.includes(path)
                            || !SHA256.matcher(entry.getValue().sha256()).matches()
                            || files.putIfAbsent(path, entry.getValue()) != null)
                        throw new IOException("清单含重复、非法或被排除的文件: " + path);
                }
                for (String path : part.emptyDirectories()) {
                    EnvironmentDirectoryTransaction.validateRelativePath(path);
                    if (!policy.includes(path) || files.containsKey(path) || !directories.add(path))
                        throw new IOException("清单含重复、非法或被排除的目录: " + path);
                }
                if (offset() != from + count) throw new IOException("清单页含损坏条目");
                return offset() == total;
            } catch (RuntimeException malformed) {
                throw new IOException("服务端清单分页格式非法", malformed);
            }
        }

        private static int number(JsonObject json, String name) throws IOException {
            var value = json.getAsJsonPrimitive(name);
            if (value == null || !value.isNumber()) throw new IOException("缺少清单分页参数");
            return value.getAsBigDecimal().intValueExact();
        }

        EnvironmentManifest finish() throws IOException {
            var result = new EnvironmentManifest(files, directories);
            if (offset() != total || !result.globalHash().equals(hash))
                throw new IOException("服务端清单 filteredHash 或文件条目校验失败");
            return result;
        }
    }
}
