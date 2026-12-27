package imsng.player_to_player.env;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageType;
import imsng.player_to_player.util.JsonUtil;

import java.util.*;

/**
 * 使用已有 ENV_UPLOAD 的可选批量格式。每个文件仍独立做基础哈希校验和确认，
 * 二进制区按顺序串接，整批先校验完整边界，再交给文件写入层。旧中心不声明能力时发单文件。
 */
public final class EnvironmentUploadBatch {
    public static final int MAX_BYTES = 8 * 1024 * 1024;
    /** 旧端继续只使用单帧；大文档需要服务器在策略回执中明确声明，普通配置仍为原上限。 */
    public static final int MAX_DOCUMENT = 64 * 1024 * 1024;
    public static final int PART_BYTES = 1024 * 1024;
    public static final int MAX_FILES = 128;
    public static final int MAX_PATH = 1024;

    public record Change(String path, String base, byte[] bytes) {
        int size() { return bytes == null ? 0 : bytes.length; }
        JsonObject header() {
            JsonObject json = new JsonObject();
            json.addProperty("path", path);
            json.addProperty("baseSha256", base);
            json.addProperty("delete", bytes == null);
            json.addProperty("length", size());
            return json;
        }
    }

    private EnvironmentUploadBatch() { }

    static ControlMessage part(Change file, UUID merge, String digest, int offset) {
        var header = file.header();
        header.addProperty("action", "document_part");
        header.addProperty("documentHash", digest);
        header.addProperty("totalLength", file.size());
        header.addProperty("offset", offset);
        if (merge != null) header.addProperty("mergeId", merge.toString());
        return ControlMessage.of(MessageType.ENV_UPLOAD, header,
                Arrays.copyOfRange(file.bytes(), offset, Math.min(file.size(), offset + PART_BYTES)));
    }

    static ControlMessage encode(List<Change> files, UUID merge) {
        JsonObject json;
        byte[] binary;
        if (files.size() == 1) {
            json = files.get(0).header();
            binary = files.get(0).bytes();
        } else {
            json = new JsonObject();
            JsonArray entries = new JsonArray();
            binary = new byte[files.stream().mapToInt(Change::size).sum()];
            int offset = 0;
            for (Change file : files) {
                entries.add(file.header());
                if (file.bytes() != null) System.arraycopy(file.bytes(), 0, binary, offset, file.size());
                offset += file.size();
            }
            json.add("files", entries);
        }
        if (merge != null) json.addProperty("mergeId", merge.toString());
        return ControlMessage.of(MessageType.ENV_UPLOAD, json, binary);
    }

    public static List<Change> decode(ControlMessage request, int maxBytes) {
        byte[] binary = request.binary();
        if (binary.length > MAX_BYTES) throw new IllegalArgumentException("上传总长度超限");
        JsonObject json = request.json();
        boolean batch = json.has("files");
        JsonArray files = batch ? json.getAsJsonArray("files") : new JsonArray();
        if (!batch) files.add(json);
        if (files.size() == 0 || files.size() > MAX_FILES) throw new IllegalArgumentException("上传数量非法");
        int offset = 0;
        List<Change> result = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (var element : files) {
            var header = element.getAsJsonObject();
            String path = JsonUtil.getString(header, "path", "");
            int length = batch ? JsonUtil.getInt(header, "length", -1) : binary.length;
            boolean delete = JsonUtil.getBoolean(header, "delete", false);
            if (path.isEmpty() || path.length() > MAX_PATH || !seen.add(path)
                    || length < 0 || length > maxBytes || length > binary.length - offset
                    || (delete && length != 0)) throw new IllegalArgumentException("上传文件边界非法");
            result.add(new Change(path, JsonUtil.getString(header, "baseSha256", ""),
                    delete ? null : batch ? Arrays.copyOfRange(binary, offset, offset + length) : binary));
            offset += length;
        }
        if (offset != binary.length) throw new IllegalArgumentException("上传附带多余字节");
        return result;
    }
}
