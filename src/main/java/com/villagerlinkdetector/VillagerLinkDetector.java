package com.villagerlinkdetector;

import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.AbstractBedBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.ExtractLevelRenderStateEvent;
import net.neoforged.neoforge.client.event.RegisterClientCommandsEvent;
import net.neoforged.neoforge.client.event.RegisterHudLayersEvent;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import net.neoforged.neoforge.client.event.SubmitCustomGeometryEvent;
import net.neoforged.neoforge.client.gui.IConfigScreenFactory;
import net.neoforged.neoforge.client.gui.VanillaHudLayers;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.entity.EntityJoinLevelEvent;
import net.neoforged.neoforge.event.entity.EntityLeaveLevelEvent;
import net.neoforged.neoforge.event.level.ChunkEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Mod(value = VillagerLinkDetector.MOD_ID, dist = Dist.CLIENT)
public final class VillagerLinkDetector {
	public static final String MOD_ID = "villager_link_detector";
	public static final String CONFIG_DIR = "villager-link-detector";
	public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);
	public static final ModConfig CONFIG = new ModConfig();

	public enum DisplayMode {
		TARGET_ONLY("vld.mode.target_only"),
		ALL_NEARBY("vld.mode.all_nearby"),
		CONFLICTS_AND_UNBOUND("vld.mode.conflicts_and_unbound");

		private final String translationKey;

		DisplayMode(String translationKey) {
			this.translationKey = translationKey;
		}

		public DisplayMode next() {
			DisplayMode[] vals = values();
			return vals[(ordinal() + 1) % vals.length];
		}

		public String label() {
			return I18n.get(translationKey);
		}
	}

	private static final KeyMapping.Category KEY_CATEGORY = new KeyMapping.Category(
		Identifier.fromNamespaceAndPath(CONFIG_DIR, "main")
	);

	private static final KeyMapping TOGGLE_KEY = new KeyMapping(
		"key.villager-link-detector.toggle",
		InputConstants.Type.KEYBOARD,
		InputConstants.KEY_V,
		KEY_CATEGORY
	);

	private static final KeyMapping MODE_KEY = new KeyMapping(
		"key.villager-link-detector.mode",
		InputConstants.Type.KEYBOARD,
		InputConstants.KEY_B,
		KEY_CATEGORY
	);

	private static final KeyMapping CLEAR_KEY = new KeyMapping(
		"key.villager-link-detector.clear",
		InputConstants.Type.KEYBOARD,
		InputConstants.KEY_N,
		KEY_CATEGORY
	);

	private static final WorkstationIndex INDEX = new WorkstationIndex();
	private static final LinkStore STORE = new LinkStore();
	private static final LinkDetector DETECTOR = new LinkDetector(INDEX, STORE, CONFIG);
	private static final LinkRenderer RENDERER = new LinkRenderer(INDEX, STORE, DETECTOR, CONFIG);
	private static final LinkHud HUD = new LinkHud(STORE, CONFIG);

	public static volatile boolean overlayEnabled = true;
	public static volatile DisplayMode mode = DisplayMode.ALL_NEARBY;

	private static volatile boolean openConfigNextTick;
	private static ClientLevel activeLevel;
	private static ResourceKey<Level> activeDim;

	public VillagerLinkDetector(IEventBus modBus, ModContainer container) {
		CONFIG.load();

		container.registerExtensionPoint(IConfigScreenFactory.class, (c, parent) -> new ConfigScreen(parent, CONFIG));

		modBus.addListener(RegisterKeyMappingsEvent.class, e -> {
			e.registerCategory(KEY_CATEGORY);
			e.register(TOGGLE_KEY);
			e.register(MODE_KEY);
			e.register(CLEAR_KEY);
		});

		modBus.addListener(RegisterHudLayersEvent.class, e ->
			e.registerAbove(VanillaHudLayers.CROSSHAIR, Identifier.fromNamespaceAndPath(MOD_ID, "hud"), HUD)
		);

		IEventBus bus = NeoForge.EVENT_BUS;
		bus.addListener(RegisterClientCommandsEvent.class, e ->
			VldCommands.register(e.getDispatcher(), INDEX, STORE, CONFIG)
		);
		bus.addListener(ChunkEvent.Load.class, e -> {
			if (e.getLevel() instanceof ClientLevel level) {
				ensureContext(Minecraft.getInstance(), level);
				INDEX.onChunkLoad(e.getChunk());
			}
		});
		bus.addListener(ChunkEvent.Unload.class, e -> {
			if (e.getLevel() == activeLevel) {
				INDEX.onChunkUnload(e.getChunk().getPos());
			}
		});
		bus.addListener(EntityJoinLevelEvent.class, e -> {
			if (e.getLevel() instanceof ClientLevel level) {
				ensureContext(Minecraft.getInstance(), level);
				DETECTOR.onEntityLoad(e.getEntity());
			}
		});
		bus.addListener(EntityLeaveLevelEvent.class, e -> {
			if (e.getLevel() == activeLevel) {
				DETECTOR.onEntityUnload(e.getEntity());
			}
		});
		bus.addListener(ClientPlayerNetworkEvent.LoggingOut.class, e -> resetContext(Minecraft.getInstance()));
		bus.addListener(ClientTickEvent.Post.class, e -> onEndTick(Minecraft.getInstance()));
		bus.addListener(ExtractLevelRenderStateEvent.class, e -> RENDERER.extract(e.getLevel(), e.getDeltaTracker()));
		bus.addListener(SubmitCustomGeometryEvent.class, e ->
			RENDERER.collectSubmits(e.getLevelRenderState(), e.getSubmitNodeCollector(), e.getPoseStack())
		);
	}

	private static void onEndTick(Minecraft mc) {
		if (openConfigNextTick) {
			openConfigNextTick = false;
			mc.gui.setScreen(new ConfigScreen(null, CONFIG));
		}
		if (mc.level == null) {
			if (activeLevel != null) {
				resetContext(mc);
			}
			return;
		}
		ensureContext(mc, mc.level);
		handleKeys(mc);
		DETECTOR.tick(mc.level);
		STORE.tickSave();
	}

	public static void requestOpenConfig() {
		openConfigNextTick = true;
	}

	public static void onSoundPacket(ClientboundSoundPacket packet) {
		ClientLevel level = Minecraft.getInstance().level;
		if (level != null) {
			DETECTOR.onWorkSound(level, packet.getSound().value(), packet.getX(), packet.getY(), packet.getZ());
		}
	}

	public static void onVillagerEntityEvent(Villager villager, byte id) {
		DETECTOR.onVillagerEntityEvent(villager, id);
	}

	public static void onBlockUpdate(ClientLevel level, BlockPos pos, BlockState state) {
		Minecraft mc = Minecraft.getInstance();
		if (level != mc.level) {
			return;
		}
		ensureContext(mc, level);
		boolean newlyPlaced = INDEX.onBlockUpdate(pos, state);
		DETECTOR.onBlockUpdate(level, pos, state, newlyPlaced);
	}

	private static void ensureContext(Minecraft mc, ClientLevel level) {
		if (level == activeLevel && level.dimension().equals(activeDim)) {
			return;
		}
		// Reset chunk index before CHUNK_LOAD callbacks populate the incoming dimension.
		activeLevel = level;
		activeDim = level.dimension();
		INDEX.clear();
		DETECTOR.reset();
		STORE.switchContext(mc, level);
	}

	private static void resetContext(Minecraft mc) {
		activeLevel = null;
		activeDim = null;
		INDEX.clear();
		DETECTOR.reset();
		STORE.switchContext(mc, null);
	}

	private static void handleKeys(Minecraft mc) {
		while (TOGGLE_KEY.consumeClick()) {
			overlayEnabled = !overlayEnabled;
			notifyPlayer(mc, Component.translatable(
				"vld.msg.overlay",
				Component.translatable(overlayEnabled ? "vld.state.on" : "vld.state.off")
			));
		}
		while (MODE_KEY.consumeClick()) {
			mode = mode.next();
			String label = mode == DisplayMode.ALL_NEARBY
				? I18n.get("vld.mode.all_nearby_radius", CONFIG.nearbyRadius)
				: mode.label();
			notifyPlayer(mc, Component.translatable("vld.msg.mode", label));
		}
		while (CLEAR_KEY.consumeClick()) {
			if (mc.player == null || mc.level == null) {
				continue;
			}
			if (mc.hasShiftDown()) {
				int count = STORE.clearInRadius(mc.player.position(), 16.0, mc.level);
				notifyPlayer(mc, Component.translatable("vld.msg.cleared_radius", 16, count));
				continue;
			}
			int count = clearHovered(mc);
			notifyPlayer(mc, count > 0
				? Component.translatable("vld.msg.cleared", count)
				: Component.translatable("vld.msg.no_target_links"));
		}
	}

	private static int clearHovered(Minecraft mc) {
		if (mc.crosshairPickEntity instanceof Villager v) {
			int count = (STORE.getJobLink(v.getUUID()) != null ? 1 : 0) + (STORE.getBedLink(v.getUUID()) != null ? 1 : 0);
			STORE.removeAllForVillager(v.getUUID());
			return count;
		}
		if (mc.hitResult instanceof BlockHitResult bhr && bhr.getType() == HitResult.Type.BLOCK && mc.level != null) {
			BlockPos pos = bhr.getBlockPos();
			BlockState state = mc.level.getBlockState(pos);
			if (state.getBlock() instanceof AbstractBedBlock) {
				BlockPos head = WorkstationIndex.resolveBedHeadPos(mc.level, pos, state);
				return head != null ? STORE.clearAtPos(head) : 0;
			}
			return STORE.clearAtPos(pos.immutable());
		}
		return 0;
	}

	private static void notifyPlayer(Minecraft mc, Component message) {
		if (mc.player != null) {
			mc.player.sendOverlayMessage(message);
		}
	}
}
