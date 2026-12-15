package imsng.player_to_player.config;

/** 中转和回源配置共用的主机端口解析。这里只拆分字符串，不在握手线程进行 DNS 查询。 */
public record ServiceAddress(String host, int port) {
    public static ServiceAddress parse(String value, int defaultPort) {
        String address = value.trim();
        int separator = address.lastIndexOf(':');
        if (address.startsWith("[")) {
            // IPv6 带端口时必须用方括号。传给 TCP 连接器的主机名不含括号。
            int end = address.indexOf(']');
            if (end > 1 && end == address.length() - 1) {
                return new ServiceAddress(address.substring(1, end), defaultPort);
            }
            if (end <= 1 || separator != end + 1) return new ServiceAddress(address, defaultPort);
        } else if (separator <= 0 || address.indexOf(':') != separator) {
            // 裸 IPv6 最后一组即使全是十进制数字也属于地址。
            return new ServiceAddress(address, defaultPort);
        }
        try {
            int port = Integer.parseInt(address.substring(separator + 1));
            String host = address.startsWith("[") ? address.substring(1, separator - 1) : address.substring(0, separator);
            return new ServiceAddress(host, port);
        } catch (NumberFormatException ignored) {
            return new ServiceAddress(address, defaultPort);
        }
    }
}
