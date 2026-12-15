package imsng.player_to_player.util;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;

/** 回收目录前逐段检查。Windows 的目录联接也可能表现为 isOther，不能只判断符号链接。 */
public final class ManagedPath {
    private ManagedPath() { }

    public static void check(Path path) throws IOException {
        try {
            check(path, Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS));
        } catch (NoSuchFileException absent) {
            // 安装前路径可以尚未创建。其他访问异常必须传播，禁止带病清理。
        }
    }

    public static void check(Path path, BasicFileAttributes attributes) throws IOException {
        if (attributes.isSymbolicLink() || attributes.isOther()) {
            throw new IOException("环境路径不能经过链接或特殊文件: " + path);
        }
    }
}
