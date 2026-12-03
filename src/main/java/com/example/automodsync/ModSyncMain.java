package com.example.automodsync;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.common.ModConfigSpec;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.server.ServerStartingEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import net.neoforged.neoforge.network.registration.PayloadRegistrar;
import net.minecraft.network.codec.StreamCodec;
import net.neoforged.neoforge.network.PacketDistributor;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import org.apache.commons.lang3.tuple.Pair;

import java.util.ArrayList;
import java.util.List;

@Mod(ModSyncMain.MODID)
public class ModSyncMain {
    public static final String MODID = "automodsync";

    public static final CommonConfig CONFIG;
    public static final ModConfigSpec CONFIG_SPEC;
    static {
        Pair<CommonConfig, ModConfigSpec> pair = new ModConfigSpec.Builder().configure(CommonConfig::new);
        CONFIG_SPEC = pair.getRight();
        CONFIG = pair.getLeft();
    }
    public static class CommonConfig {
        public final ModConfigSpec.IntValue serverPort;
        public final ModConfigSpec.IntValue httpWorkerThreads;
        public final ModConfigSpec.ConfigValue<String> syncUrl;
        public final ModConfigSpec.BooleanValue preferExternalDownloads;
        public final ModConfigSpec.BooleanValue allowDirectoryDeletion;

        public CommonConfig(ModConfigSpec.Builder builder) {
            builder.push("general");
            serverPort = builder.comment("HTTP Server Port").defineInRange("serverPort", 8899, 1024, 65535);
            httpWorkerThreads = builder.comment(
                            "Number of HTTP worker threads used for manifests and file downloads.",
                            "Increase this when many clients synchronize at the same time. Recommended range: 4-16.")
                    .defineInRange("httpWorkerThreads", 8, 2, 64);
            syncUrl = builder.comment("Public URL for clients").define("syncUrl", "");
            preferExternalDownloads = builder.comment(
                            "When the client cache misses, try external mod download sources before the server warehouse.")
                    .define("preferExternalDownloads", false);
            allowDirectoryDeletion = builder.comment("Allow rules.json to delete directories recursively. DANGEROUS!")
                    .define("allowDirectoryDeletion", false);
            builder.pop();
        }
    }

    private static final String PROTOCOL = "8-neoforge-1.21.1";

    public ModSyncMain(IEventBus modEventBus, ModContainer container) {
        container.registerConfig(ModConfig.Type.COMMON, CONFIG_SPEC);
        modEventBus.addListener(this::registerPayloads);
        NeoForge.EVENT_BUS.register(this);
    }

    private void registerPayloads(RegisterPayloadHandlersEvent event) {
        PayloadRegistrar registrar = event.registrar(PROTOCOL);
        registrar.playToClient(SyncUrlPacket.TYPE, SyncUrlPacket.STREAM_CODEC, SyncUrlPacket::handle);
        registrar.playToClient(VersionPacket.TYPE, VersionPacket.STREAM_CODEC, VersionPacket::handle);
        registrar.playToClient(VerificationRequestPacket.TYPE, VerificationRequestPacket.STREAM_CODEC, VerificationRequestPacket::handle);
        registrar.playToServer(AdminArtifactStartPacket.TYPE, AdminArtifactStartPacket.STREAM_CODEC, AdminArtifactStartPacket::handle);
        registrar.playToServer(AdminArtifactChunkPacket.TYPE, AdminArtifactChunkPacket.STREAM_CODEC, AdminArtifactChunkPacket::handle);
        registrar.playToServer(AdminArtifactCompletePacket.TYPE, AdminArtifactCompletePacket.STREAM_CODEC, AdminArtifactCompletePacket::handle);
        registrar.playToServer(VerificationResponsePacket.TYPE, VerificationResponsePacket.STREAM_CODEC, VerificationResponsePacket::handle);
        registrar.playToClient(VerificationCompletePacket.TYPE, VerificationCompletePacket.STREAM_CODEC, VerificationCompletePacket::handle);
    }
    @SubscribeEvent
    public void onPlayerLoggedIn(PlayerEvent.PlayerLoggedInEvent event) {
        if (event.getEntity() instanceof ServerPlayer serverPlayer) {
            String url = CONFIG.syncUrl.get();
            if (url != null && !url.isEmpty()) {
                PacketDistributor.sendToPlayer(serverPlayer, new SyncUrlPacket(url));
            }
            // 🟢 发送服务端版本号
            PacketDistributor.sendToPlayer(serverPlayer, new VersionPacket(
                    ServerSideManager.getCurrentVersion(), ServerSideManager.getCurrentRevision(),
                    ServerSideManager.getCurrentVerificationStatus()));
            if (ServerSideManager.isVerificationAdministrator(serverPlayer)
                    && ServerSideManager.hasPendingVerification()) {
                scheduleAdministratorVerification(serverPlayer);
            }
        }
    }

    private void scheduleAdministratorVerification(ServerPlayer loginPlayer) {
        Thread stabilityCheck = new Thread(() -> {
            try {
                Thread.sleep(10_000L);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            }
            if (loginPlayer.getServer() == null) return;
            loginPlayer.getServer().execute(() -> {
                ServerPlayer activePlayer = loginPlayer.getServer().getPlayerList()
                        .getPlayer(loginPlayer.getUUID());
                if (activePlayer != loginPlayer
                        || activePlayer.hasDisconnected()
                        || !ServerSideManager.isVerificationAdministrator(activePlayer)
                        || !ServerSideManager.hasPendingVerification()) return;
                PacketDistributor.sendToPlayer(activePlayer,
                        new VerificationRequestPacket(ServerSideManager.getCurrentVersion(),
                                ServerSideManager.getChangedModIdsForVerification(),
                                ServerSideManager.getChangedModHashesForVerification()));
            });
        }, "AutoModSync-Verification-Stability");
        stabilityCheck.setDaemon(true);
        stabilityCheck.start();
    }

    @SubscribeEvent
    public void onServerStarting(ServerStartingEvent event) {
        if (event.getServer().isDedicatedServer()) ServerSideManager.startServerLogic();
    }

    @SubscribeEvent
    public void onServerStopping(ServerStoppingEvent event) {
        ServerSideManager.stopServer();
    }

    public static class SyncUrlPacket implements CustomPacketPayload {
        public static final Type<SyncUrlPacket> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath(MODID, "sync_url"));
        public static final StreamCodec<FriendlyByteBuf, SyncUrlPacket> STREAM_CODEC =
                StreamCodec.of((buf, msg) -> encode(msg, buf), SyncUrlPacket::decode);
        @Override public Type<SyncUrlPacket> type() { return TYPE; }
        private final String url;
        public SyncUrlPacket(String url) { this.url = url; }
        public static void encode(SyncUrlPacket msg, FriendlyByteBuf buf) { buf.writeUtf(msg.url); }
        public static SyncUrlPacket decode(FriendlyByteBuf buf) { return new SyncUrlPacket(buf.readUtf()); }
        public static void handle(SyncUrlPacket msg, IPayloadContext ctx) {
            ctx.enqueueWork(() -> {
                ClientSideManager.updateCachedUrl(msg.url);
            });

        }
    }

    // 🟢 恢复版本包定义
    public static class VersionPacket implements CustomPacketPayload {
        public static final Type<VersionPacket> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath(MODID, "version"));
        public static final StreamCodec<FriendlyByteBuf, VersionPacket> STREAM_CODEC =
                StreamCodec.of((buf, msg) -> encode(msg, buf), VersionPacket::decode);
        @Override public Type<VersionPacket> type() { return TYPE; }
        private final int ver;
        private final int revision;
        private final ServerSideManager.VerificationStatus status;
        public VersionPacket(int ver, int revision, ServerSideManager.VerificationStatus status) {
            this.ver = ver; this.revision = revision; this.status = status;
        }
        public static void encode(VersionPacket msg, FriendlyByteBuf buf) {
            buf.writeInt(msg.ver); buf.writeInt(msg.revision); buf.writeEnum(msg.status);
        }
        public static VersionPacket decode(FriendlyByteBuf buf) {
            return new VersionPacket(buf.readInt(), buf.readInt(),
                    buf.readEnum(ServerSideManager.VerificationStatus.class));
        }
        public static void handle(VersionPacket msg, IPayloadContext ctx) {
            ctx.enqueueWork(() -> {
                // 安全调用客户端逻辑
                ClientSideManager.setServerVersion(msg.ver, msg.revision, msg.status);
            });

        }
    }

    public static class VerificationRequestPacket implements CustomPacketPayload {
        public static final Type<VerificationRequestPacket> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath(MODID, "verification_request"));
        public static final StreamCodec<FriendlyByteBuf, VerificationRequestPacket> STREAM_CODEC =
                StreamCodec.of((buf, msg) -> encode(msg, buf), VerificationRequestPacket::decode);
        @Override public Type<VerificationRequestPacket> type() { return TYPE; }
        private final int candidateVersion;
        private final List<String> changedModIds;
        private final List<String> changedServerHashes;
        public VerificationRequestPacket(int candidateVersion, List<String> changedModIds,
                                         List<String> changedServerHashes) {
            this.candidateVersion = candidateVersion;
            this.changedModIds = changedModIds == null ? new ArrayList<>() : changedModIds;
            this.changedServerHashes = changedServerHashes == null ? new ArrayList<>() : changedServerHashes;
        }
        public static void encode(VerificationRequestPacket msg, FriendlyByteBuf buf) {
            buf.writeInt(msg.candidateVersion);
            buf.writeCollection(msg.changedModIds, (target, value) -> target.writeUtf(value, 128));
            buf.writeCollection(msg.changedServerHashes, (target, value) -> target.writeUtf(value, 40));
        }
        public static VerificationRequestPacket decode(FriendlyByteBuf buf) {
            return new VerificationRequestPacket(buf.readInt(), buf.readList(source -> source.readUtf(128)),
                    buf.readList(source -> source.readUtf(40)));
        }
        public static void handle(VerificationRequestPacket msg,
                                  IPayloadContext ctx) {
            ctx.enqueueWork(() -> ClientSideManager.respondToVerification(msg.candidateVersion, msg.changedModIds, msg.changedServerHashes));

        }
    }

    public static class AdminArtifactStartPacket implements CustomPacketPayload {
        public static final Type<AdminArtifactStartPacket> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath(MODID, "admin_artifact_start"));
        public static final StreamCodec<FriendlyByteBuf, AdminArtifactStartPacket> STREAM_CODEC =
                StreamCodec.of((buf, msg) -> encode(msg, buf), AdminArtifactStartPacket::decode);
        @Override public Type<AdminArtifactStartPacket> type() { return TYPE; }
        private final int candidateVersion;
        private final String fileName;
        private final String hash;
        private final long size;
        private final List<String> modIds;
        public AdminArtifactStartPacket(int candidateVersion, String fileName, String hash,
                                        long size, List<String> modIds) {
            this.candidateVersion = candidateVersion; this.fileName = fileName; this.hash = hash;
            this.size = size; this.modIds = modIds == null ? new ArrayList<>() : modIds;
        }
        public static void encode(AdminArtifactStartPacket msg, FriendlyByteBuf buf) {
            buf.writeInt(msg.candidateVersion); buf.writeUtf(msg.fileName, 512);
            buf.writeUtf(msg.hash, 40); buf.writeLong(msg.size);
            buf.writeCollection(msg.modIds, (target, value) -> target.writeUtf(value, 128));
        }
        public static AdminArtifactStartPacket decode(FriendlyByteBuf buf) {
            return new AdminArtifactStartPacket(buf.readInt(), buf.readUtf(512), buf.readUtf(40),
                    buf.readLong(), buf.readList(source -> source.readUtf(128)));
        }
        public static void handle(AdminArtifactStartPacket msg,
                                  IPayloadContext ctx) {
            ServerPlayer sender = (ServerPlayer) ctx.player();
            ctx.enqueueWork(() -> ServerSideManager.beginAdminArtifactUpload(sender,
                    msg.candidateVersion, msg.fileName, msg.hash, msg.size, msg.modIds));

        }
    }

    public static class AdminArtifactChunkPacket implements CustomPacketPayload {
        public static final Type<AdminArtifactChunkPacket> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath(MODID, "admin_artifact_chunk"));
        public static final StreamCodec<FriendlyByteBuf, AdminArtifactChunkPacket> STREAM_CODEC =
                StreamCodec.of((buf, msg) -> encode(msg, buf), AdminArtifactChunkPacket::decode);
        @Override public Type<AdminArtifactChunkPacket> type() { return TYPE; }
        private final int candidateVersion;
        private final String hash;
        private final long offset;
        private final byte[] data;
        public AdminArtifactChunkPacket(int candidateVersion, String hash, long offset, byte[] data) {
            this.candidateVersion = candidateVersion; this.hash = hash; this.offset = offset; this.data = data;
        }
        public static void encode(AdminArtifactChunkPacket msg, FriendlyByteBuf buf) {
            buf.writeInt(msg.candidateVersion); buf.writeUtf(msg.hash, 40); buf.writeLong(msg.offset);
            buf.writeByteArray(msg.data);
        }
        public static AdminArtifactChunkPacket decode(FriendlyByteBuf buf) {
            return new AdminArtifactChunkPacket(buf.readInt(), buf.readUtf(40), buf.readLong(),
                    buf.readByteArray(30 * 1024));
        }
        public static void handle(AdminArtifactChunkPacket msg,
                                  IPayloadContext ctx) {
            ServerPlayer sender = (ServerPlayer) ctx.player();
            ctx.enqueueWork(() -> ServerSideManager.appendAdminArtifactUpload(sender,
                    msg.candidateVersion, msg.hash, msg.offset, msg.data));

        }
    }

    public static class AdminArtifactCompletePacket implements CustomPacketPayload {
        public static final Type<AdminArtifactCompletePacket> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath(MODID, "admin_artifact_complete"));
        public static final StreamCodec<FriendlyByteBuf, AdminArtifactCompletePacket> STREAM_CODEC =
                StreamCodec.of((buf, msg) -> encode(msg, buf), AdminArtifactCompletePacket::decode);
        @Override public Type<AdminArtifactCompletePacket> type() { return TYPE; }
        private final int candidateVersion;
        private final String hash;
        public AdminArtifactCompletePacket(int candidateVersion, String hash) {
            this.candidateVersion = candidateVersion; this.hash = hash;
        }
        public static void encode(AdminArtifactCompletePacket msg, FriendlyByteBuf buf) {
            buf.writeInt(msg.candidateVersion); buf.writeUtf(msg.hash, 40);
        }
        public static AdminArtifactCompletePacket decode(FriendlyByteBuf buf) {
            return new AdminArtifactCompletePacket(buf.readInt(), buf.readUtf(40));
        }
        public static void handle(AdminArtifactCompletePacket msg,
                                  IPayloadContext ctx) {
            ServerPlayer sender = (ServerPlayer) ctx.player();
            ctx.enqueueWork(() -> ServerSideManager.finishAdminArtifactUpload(sender,
                    msg.candidateVersion, msg.hash));

        }
    }

    public static class VerificationResponsePacket implements CustomPacketPayload {
        public static final Type<VerificationResponsePacket> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath(MODID, "verification_response"));
        public static final StreamCodec<FriendlyByteBuf, VerificationResponsePacket> STREAM_CODEC =
                StreamCodec.of((buf, msg) -> encode(msg, buf), VerificationResponsePacket::decode);
        @Override public Type<VerificationResponsePacket> type() { return TYPE; }
        private final int candidateVersion;
        private final List<ServerSideManager.AdminModState> states;
        public VerificationResponsePacket(int candidateVersion, List<ServerSideManager.AdminModState> states) {
            this.candidateVersion = candidateVersion;
            this.states = states == null ? new ArrayList<>() : states;
        }
        public static void encode(VerificationResponsePacket msg, FriendlyByteBuf buf) {
            buf.writeInt(msg.candidateVersion);
            int count = Math.min(msg.states.size(), 2048);
            buf.writeVarInt(count);
            for (int i = 0; i < count; i++) {
                ServerSideManager.AdminModState state = msg.states.get(i);
                buf.writeUtf(state.modId == null ? "" : state.modId, 128);
                buf.writeUtf(state.fileName == null ? "" : state.fileName, 512);
                buf.writeUtf(state.hash == null ? "" : state.hash, 40);
                buf.writeUtf(state.previousHash == null ? "" : state.previousHash, 40);
                buf.writeBoolean(state.baselineKnown);
                buf.writeBoolean(state.administratorAddedClientArtifact);
                buf.writeBoolean(state.administratorRemovedClientArtifact);
            }
        }
        public static VerificationResponsePacket decode(FriendlyByteBuf buf) {
            int candidate = buf.readInt();
            int count = Math.min(buf.readVarInt(), 2048);
            List<ServerSideManager.AdminModState> result = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                result.add(new ServerSideManager.AdminModState(
                        buf.readUtf(128), buf.readUtf(512), buf.readUtf(40),
                        buf.readUtf(40), buf.readBoolean(), buf.readBoolean(), buf.readBoolean()));
            }
            return new VerificationResponsePacket(candidate, result);
        }
        public static void handle(VerificationResponsePacket msg,
                                  IPayloadContext ctx) {
            ServerPlayer sender = (ServerPlayer) ctx.player();
            ctx.enqueueWork(() -> {
                if (ServerSideManager.submitAdminVerification(sender, msg.candidateVersion, msg.states)
                        && sender != null) {
                    boolean clientChangesPublished = ServerSideManager.getCurrentVersion() > msg.candidateVersion;
                    VersionPacket published = new VersionPacket(ServerSideManager.getCurrentVersion(),
                            ServerSideManager.getCurrentRevision(), ServerSideManager.getCurrentVerificationStatus());
                    for (ServerPlayer player : sender.getServer().getPlayerList().getPlayers()) {
                        PacketDistributor.sendToPlayer(player, published);
                    }
                    PacketDistributor.sendToPlayer(sender,
                            new VerificationCompletePacket(ServerSideManager.getCurrentVersion(),
                                    ServerSideManager.getCurrentRevision()));
                    if (clientChangesPublished) {
                        sender.sendSystemMessage(net.minecraft.network.chat.Component.literal(
                                "§a[AutoModSync] 检测到客户端改动，已自动推送 v"
                                        + ServerSideManager.getCurrentVersion() + "（候选版本 +1）"));
                    }
                }
            });

        }
    }

    public static class VerificationCompletePacket implements CustomPacketPayload {
        public static final Type<VerificationCompletePacket> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath(MODID, "verification_complete"));
        public static final StreamCodec<FriendlyByteBuf, VerificationCompletePacket> STREAM_CODEC =
                StreamCodec.of((buf, msg) -> encode(msg, buf), VerificationCompletePacket::decode);
        @Override public Type<VerificationCompletePacket> type() { return TYPE; }
        private final int version;
        private final int revision;
        public VerificationCompletePacket(int version, int revision) {
            this.version = version; this.revision = revision;
        }
        public static void encode(VerificationCompletePacket msg, FriendlyByteBuf buf) {
            buf.writeInt(msg.version); buf.writeInt(msg.revision);
        }
        public static VerificationCompletePacket decode(FriendlyByteBuf buf) {
            return new VerificationCompletePacket(buf.readInt(), buf.readInt());
        }
        public static void handle(VerificationCompletePacket msg,
                                  IPayloadContext ctx) {
            ctx.enqueueWork(() -> ClientSideManager.commitAdministratorVerification(msg.version, msg.revision));

        }
    }
}
