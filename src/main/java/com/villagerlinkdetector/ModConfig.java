package com.villagerlinkdetector;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.resources.ResourceKey;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.npc.villager.VillagerProfession;

public final class ModConfig {
	public enum HudPosition {
		CROSSHAIR("vld.hud_pos.crosshair"),
		TOP_LEFT("vld.hud_pos.top_left"),
		TOP_RIGHT("vld.hud_pos.top_right"),
		BOTTOM_LEFT("vld.hud_pos.bottom_left");

		private final String translationKey;

		HudPosition(String translationKey) {
			this.translationKey = translationKey;
		}

		public HudPosition next() {
			HudPosition[] vals = values();
			return vals[(ordinal() + 1) % vals.length];
		}

		public String label() {
			return I18n.get(translationKey);
		}
	}

	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

	public volatile int nearbyRadius = 48;
	public volatile boolean showWorkstations = true;
	public volatile boolean showBeds = true;
	public volatile boolean showHijackAlerts = true;
	public volatile boolean showSoundRange = false;
	public volatile boolean showScanRange = false;
	public volatile float lineWidth = 2.0F;
	public volatile float lineAlpha = 0.80F;
	public volatile HudPosition hudPosition = HudPosition.CROSSHAIR;
	public volatile int staleWorkMinutes = 20;

	public transient volatile ResourceKey<VillagerProfession> professionFilter;

	public void load() {
		Path path = configPath();
		if (!Files.isRegularFile(path)) {
			return;
		}
		try {
			ModConfig loaded = GSON.fromJson(Files.readString(path), ModConfig.class);
			if (loaded == null) {
				return;
			}
			nearbyRadius = Mth.clamp(loaded.nearbyRadius, 16, 128);
			showWorkstations = loaded.showWorkstations;
			showBeds = loaded.showBeds;
			showHijackAlerts = loaded.showHijackAlerts;
			showSoundRange = loaded.showSoundRange;
			showScanRange = loaded.showScanRange;
			lineWidth = Mth.clamp(loaded.lineWidth, 1.0F, 5.0F);
			lineAlpha = Mth.clamp(loaded.lineAlpha, 0.20F, 1.00F);
			hudPosition = loaded.hudPosition != null ? loaded.hudPosition : HudPosition.CROSSHAIR;
			staleWorkMinutes = Mth.clamp(loaded.staleWorkMinutes, 5, 120);
		} catch (IOException | JsonParseException e) {
			VillagerLinkDetector.LOGGER.warn("Failed to load config from {}", path, e);
		}
	}

	public void save() {
		Path path = configPath();
		try {
			Path parent = path.getParent();
			if (parent != null) {
				Files.createDirectories(parent);
			}
			Path temp = path.resolveSibling(path.getFileName() + ".tmp");
			Files.writeString(temp, GSON.toJson(this));
			try {
				Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
			} catch (AtomicMoveNotSupportedException | AccessDeniedException unsupported) {
				Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING);
			}
		} catch (IOException e) {
			VillagerLinkDetector.LOGGER.warn("Failed to save config to {}", path, e);
		}
	}

	public void resetDefaults() {
		nearbyRadius = 48;
		showWorkstations = true;
		showBeds = true;
		showHijackAlerts = true;
		showSoundRange = false;
		showScanRange = false;
		lineWidth = 2.0F;
		lineAlpha = 0.80F;
		hudPosition = HudPosition.CROSSHAIR;
		staleWorkMinutes = 20;
		professionFilter = null;
		save();
	}

	private static Path configPath() {
		return FabricLoader.getInstance().getConfigDir().resolve(VillagerLinkDetector.MOD_ID).resolve("config.json");
	}
}
