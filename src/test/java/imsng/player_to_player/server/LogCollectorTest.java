package imsng.player_to_player.server;

import com.google.gson.JsonObject;
import imsng.player_to_player.netproto.ControlMessage;
import imsng.player_to_player.netproto.MessageHandler;
import imsng.player_to_player.netproto.MessageType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.*;

class LogCollectorTest {
    @TempDir Path logs;

    @Test
    void appendRollsLargeLogAndSessionResetKeepsLatestSemantics() throws Exception {
        AtomicReference<MessageHandler> handler = new AtomicReference<>();
        LogCollector.register((type, listener) -> handler.set(listener), logs);
        Path latest = logs.resolve("player-latest.log");
        // 用稀疏文件模拟长会话，首次超限需要先归档旧内容再写入新块。
        long limit = 16L * 1024 * 1024;
        try (RandomAccessFile file = new RandomAccessFile(latest.toFile(), "rw")) {
            file.setLength(limit);
        }
        handler.get().handle(null, message(true, (byte) 1));
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            // 轮转时存在很短的路径空窗。File.length 对暂时缺失的路径返回 0。
            for (long size; (size = latest.toFile().length()) == 0 || size == limit;) Thread.sleep(5);
        });
        assertEquals(1, Files.size(latest));
        try (GZIPInputStream archive = new GZIPInputStream(Files.newInputStream(logs.resolve("player-latest.log.1.gz")))) {
            assertEquals(limit, archive.transferTo(java.io.OutputStream.nullOutputStream()));
        }
        handler.get().handle(null, message(false, (byte) 2));
        handler.get().handle(null, message(true, (byte) 3));
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            while (Files.size(latest) != 2) Thread.sleep(5);
        });
        assertArrayEquals(new byte[]{2, 3}, Files.readAllBytes(latest));
    }

    private static ControlMessage message(boolean append, byte data) {
        JsonObject json = new JsonObject();
        json.addProperty("playerName", "player");
        json.addProperty("append", append);
        return ControlMessage.of(MessageType.LOG_UPLOAD, json, new byte[]{data});
    }
}
