package imsng.player_to_player.runtime;

/** 在没有玩家加载票的工作服场景验证真实 END_SERVER_TICK 采样，不手工设置预测结果。 */
final class DirectionProbe {
    private DirectionProbe() {
    }

    // 玩家从区块中心向东走两格再停下。多留一个 tick，兼容探针与模组的注册先后顺序。
    static final String SOURCE = """
            private int directionStep;
            private long directionRequests;
            private void verifyDirection() {
                if (directionStep > 6) return;
                var claims = imsng.player_to_player.group.GroupRuntime.claims();
                var east = new imsng.player_to_player.registry.ChunkKey("minecraft:overworld", INITIAL_X + 2, INITIAL_Z);
                var west = new imsng.player_to_player.registry.ChunkKey("minecraft:overworld", INITIAL_X - 2, INITIAL_Z);
                if (directionStep == 0) directionRequests = claims.loadStatistics().requests();
                if (directionStep < 4) {
                    host.setPos(host.getX() + 0.5, host.getY(), host.getZ());
                } else if (directionStep == 4) {
                    if (!claims.isApproaching(east) || claims.isApproaching(west))
                        throw new IllegalStateException("连续向东移动未识别方向，或误命中后方区块");
                } else if (directionStep == 6) {
                    if (claims.isApproaching(east) || claims.isApproaching(west)
                            || claims.loadStatistics().requests() != directionRequests)
                        throw new IllegalStateException("停下后方向未清除，或移动预测创建了额外申请");
                    host.setPos(INITIAL_X * 16.0 + 8, host.getY(), host.getZ());
                    System.out.println("SPLIT_PROBE_DIRECTION_OK east=true west=false stopped=true extraClaims=false");
                }
                directionStep++;
            }
            """;
}
