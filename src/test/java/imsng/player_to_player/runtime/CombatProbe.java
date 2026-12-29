package imsng.player_to_player.runtime;

/** 注入真实计算进程的分离探针，沿用同一名玩家已有的隔离游戏连接。 */
final class CombatProbe {
    private CombatProbe() { }

    static final String SOURCE = """
            private void verifyProtection(net.minecraft.server.level.ServerPlayer player,
                    net.minecraft.nbt.CompoundTag saved) {
                var state = saved.getCompound("player_to_player:cooldowns");
                var access = (imsng.player_to_player.group.PlayerCooldowns.Holder) player;
                if (!state.contains("spawnProtection", 3) || state.getInt("spawnProtection") != 0)
                    throw new IllegalStateException("旧登录保护已过期，仍需显式传递零刻");
                player.getAbilities().invulnerable = false;
                var damage = player.damageSources().generic();
                if (access.player_to_player$spawnTicks() <= 0 || player.hurt(damage, 4F))
                    throw new IllegalStateException("尚未收到地形回执，登录保护已提前结束");
                imsng.player_to_player.group.PlayerCooldowns.terrainReady(player);
                if (access.player_to_player$spawnTicks() != 0 || !player.hurt(damage, 4F))
                    throw new IllegalStateException("落地后仍有重复登录保护");

                // 同一刻发生另一次交接。用新的真实玩家对象走存盘与读档，但不注册成第二名在线玩家，
                // 避免探针改变分离区域、已生效的连接或玩家列表。新对象的回执先于权限绑定到达。
                var tag = new net.minecraft.nbt.CompoundTag();
                player.saveWithoutId(tag);
                var clone = new net.minecraft.server.level.ServerPlayer(player.server, player.serverLevel(),
                        player.getGameProfile(), player.clientInformation());
                clone.connection = player.connection;
                clone.load(tag);
                imsng.player_to_player.group.PlayerCooldowns.terrainReady(clone);
                imsng.player_to_player.group.PlayerCooldowns.joined(clone);
                if (clone.invulnerableTime != player.invulnerableTime || clone.invulnerableTime != 20)
                    throw new IllegalStateException("刚受击后的原版短暂保护未接续");
                var before = clone.getHealth();
                if (clone.hurt(damage, 3F) || clone.getHealth() != before)
                    throw new IllegalStateException("比上一击弱的伤害被重复结算");
                if (!clone.hurt(damage, 7F) || clone.getHealth() != before - 3F)
                    throw new IllegalStateException("下一次重击未按原版只扣差额");
                System.out.println("SPLIT_PROBE_PROTECTION_OK");
            }
            """;
}
