package imsng.player_to_player.group;

import net.minecraft.network.chat.Component;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class CommandFeedbackTest {
    @Test void typicalInventoryReplyIncludesLastSlot() {
        // 实服十个以上普通物品的 /data get entity @s Inventory 已超过原来的 512 字符。
        var feedback = new CommandFeedback();
        String inventory = "[" + "{Slot: 0b, id: \"minecraft:diamond\", Count: 13b}, ".repeat(18)
                + "{Slot: 18b, id: \"minecraft:quartz\", Count: 19b}]";
        feedback.sendSystemMessage(Component.literal(inventory));
        assertEquals(inventory, feedback.joined());
    }

    @Test void longOutputIsBoundedAndDoesNotCutThroughUnicode() {
        for (String prefix : new String[]{"物品", "包"}) {
            var feedback = new CommandFeedback();
            feedback.sendSystemMessage(Component.literal(prefix + "🧰".repeat(2500)));
            String text = feedback.joined();
            assertTrue(text.length() <= 4096);
            assertTrue(text.endsWith("…（输出已截断）"));
            assertTrue(java.nio.charset.StandardCharsets.UTF_8.newEncoder().canEncode(text));
            assertEquals(text, feedback.joined(), "读取不应该继续附加省略标记");
        }
    }

    @Test void droppingMessagesBeyondTheLineLimitIsVisible() {
        var feedback = new CommandFeedback();
        assertTrue(feedback.joined().isEmpty());
        for (int i = 1; i <= 8; i++) feedback.sendSystemMessage(Component.literal(String.valueOf(i)));
        assertEquals("1\n2\n3\n4\n5\n6\n7\n8", feedback.joined());
        feedback.sendSystemMessage(Component.literal("9"));
        assertEquals("1\n2\n3\n4\n5\n6\n7\n8…（输出已截断）", feedback.joined());
    }
}
