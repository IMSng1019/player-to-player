package imsng.player_to_player.netproto;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;

import static org.junit.jupiter.api.Assertions.assertTrue;

class ControlServerBindingTest {
    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void explicitInterfaceLeavesOtherLoopbackAddressAvailableForSamePort() throws Exception {
        // 生产控制面和中转都走单参数构造器。用第二个回环 IP 模拟独立的限速入口，
        // 若任一监听误占所有网卡，同端口的第二次绑定就会失败。
        String previous = System.setProperty("p2p.bindAddress", "127.0.0.1");
        ControlServer server = new ControlServer(0);
        try {
            server.start();
            try (ServerSocket front = new ServerSocket(server.boundPort(), 1, InetAddress.getByName("127.0.0.2"));
                 Socket client = new Socket("127.0.0.1", server.boundPort())) {
                assertTrue(front.isBound());
                assertTrue(client.isConnected());
            }
        } finally {
            server.stop();
            if (previous == null) System.clearProperty("p2p.bindAddress");
            else System.setProperty("p2p.bindAddress", previous);
        }
    }
}
