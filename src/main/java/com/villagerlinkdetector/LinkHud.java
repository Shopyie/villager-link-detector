package com.villagerlinkdetector;

import com.villagerlinkdetector.LinkStore.Confidence;
import com.villagerlinkdetector.LinkStore.LinkRecord;
import com.villagerlinkdetector.LinkStore.Source;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElement;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.npc.villager.VillagerProfession;
import net.minecraft.world.level.block.AbstractBedBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

public final class LinkHud implements HudElement {
	private static final int BG_COLOR = 0xAA10141A;
	private static final int BORDER_COLOR = 0xFF445566;
	private static final int TEXT_COLOR = 0xFFFFFFFF;
	private static final int MUTED_COLOR = 0xFFAAAAAA;
	private static final int GREEN_COLOR = 0xFF55FF55;
	private static final int YELLOW_COLOR = 0xFFFFDD55;
	private static final int CYAN_COLOR = 0xFF55DDFF;
	private static final int ORANGE_COLOR = 0xFFFF9944;
	private static final int RED_COLOR = 0xFFFF5555;

	private record HudLine(String text, int color) {
	}

	private final LinkStore store;
	private final ModConfig cfg;

	public LinkHud(LinkStore store, ModConfig cfg) {
		this.store = store;
		this.cfg = cfg;
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor extractor, DeltaTracker deltaTracker) {
		if (!VillagerLinkDetector.overlayEnabled) {
			return;
		}
		Minecraft mc = Minecraft.getInstance();
		ClientLevel level = mc.level;
		if (level == null || mc.player == null) {
			return;
		}
		if (mc.debugEntries != null && mc.debugEntries.isOverlayVisible()) {
			return;
		}

		List<HudLine> lines = buildLines(mc, level);
		if (lines.isEmpty()) {
			return;
		}
		if (cfg.professionFilter != null) {
			lines = new ArrayList<>(lines);
			lines.add(new HudLine(I18n.get("vld.hud.filter", WorkstationIndex.professionName(cfg.professionFilter)), MUTED_COLOR));
		}

		extractor.nextStratum();
		Font font = mc.font;
		int maxW = 0;
		for (HudLine line : lines) {
			maxW = Math.max(maxW, font.width(line.text()));
		}

		int pad = 5;
		int lineH = 10;
		int w = maxW + pad * 2;
		int h = lines.size() * lineH + pad * 2 - 2;
		int sw = extractor.guiWidth();
		int sh = extractor.guiHeight();

		int x;
		int y;
		switch (cfg.hudPosition) {
			case TOP_LEFT -> {
				x = 8;
				y = 8;
			}
			case TOP_RIGHT -> {
				x = Math.max(4, sw - w - 8);
				y = 8;
			}
			case BOTTOM_LEFT -> {
				x = 8;
				y = Math.max(4, sh - h - 8);
			}
			default -> {
				x = Math.min(sw / 2 + 12, Math.max(4, sw - w - 4));
				y = Math.min(sh / 2 + 12, Math.max(4, sh - h - 4));
			}
		}

		extractor.fill(x - 1, y - 1, x + w + 1, y + h + 1, BORDER_COLOR);
		extractor.fill(x, y, x + w, y + h, BG_COLOR);

		int ty = y + pad;
		for (HudLine line : lines) {
			extractor.text(font, line.text(), x + pad, ty, line.color(), true);
			ty += lineH;
		}
	}

	private List<HudLine> buildLines(Minecraft mc, ClientLevel level) {
		if (mc.crosshairPickEntity instanceof Villager v) {
			if (!cfg.showWorkstations && !cfg.showBeds) return List.of();
			if (cfg.professionFilter != null && !cfg.professionFilter.equals(LinkDetector.professionOf(v))) return List.of();
			return buildVillagerLines(level, v);
		}
		if (mc.hitResult instanceof BlockHitResult bhr && bhr.getType() == HitResult.Type.BLOCK) {
			BlockPos pos = bhr.getBlockPos();
			BlockState state = level.getBlockState(pos);
			if (cfg.showWorkstations && WorkstationIndex.isWorkstationState(state)) {
				if (cfg.professionFilter != null && !cfg.professionFilter.equals(WorkstationIndex.professionForBlock(state.getBlock()))) return List.of();
				return buildWorkstationLines(level, pos.immutable(), state);
			}
			if (cfg.showBeds && state.getBlock() instanceof AbstractBedBlock) {
				BlockPos headPos = WorkstationIndex.resolveBedHeadPos(level, pos, state);
				if (headPos != null) {
					return buildBedLines(level, headPos);
				}
			}
		}
		return List.of();
	}

	private List<HudLine> buildVillagerLines(ClientLevel level, Villager v) {
		List<HudLine> lines = new ArrayList<>(5);
		ResourceKey<VillagerProfession> prof = LinkDetector.professionOf(v);
		lines.add(new HudLine(WorkstationIndex.professionName(prof), TEXT_COLOR));

		if (cfg.showWorkstations) {
			LinkRecord job = store.getJobLink(v.getUUID());
			if (job != null) {
				double dist = v.position().distanceTo(Vec3.atCenterOf(job.pos()));
				boolean loaded = isChunkLoaded(level, job.pos());
				String txt = String.format(
					Locale.ROOT,
					"%d, %d, %d (%.1fm) %s%s",
					job.pos().getX(),
					job.pos().getY(),
					job.pos().getZ(),
					dist,
					villagerSourceTag(job.source(), job.confidence()),
					loaded ? "" : I18n.get("vld.hud.unloaded_suffix")
				);
				lines.add(new HudLine(txt, job.confidence() == Confidence.CONFIRMED ? GREEN_COLOR : YELLOW_COLOR));

				long now = System.currentTimeMillis();
				long staleMs = cfg.staleWorkMinutes * 60_000L;
				if (job.lastWorkedMs() > 0L) {
					long elapsed = Math.max(0L, now - job.lastWorkedMs());
					lines.add(new HudLine(I18n.get("vld.hud.worked", formatElapsed(elapsed)), elapsed >= staleMs ? ORANGE_COLOR : MUTED_COLOR));
				} else {
					lines.add(new HudLine(I18n.get("vld.hud.worked_none"), MUTED_COLOR));
				}

				if (job.confidence() == Confidence.CONFIRMED && loaded) {
					if (dist > 8.0 && job.lastWorkedMs() > 0L && (now - job.lastWorkedMs()) >= staleMs) {
						lines.add(new HudLine(I18n.get("vld.hud.no_access"), RED_COLOR));
					} else if (dist > 8.0 && job.lastWorkedMs() == 0L && (now - job.lastUpdatedMs()) >= 120_000L) {
						lines.add(new HudLine(I18n.get("vld.hud.far_silent"), ORANGE_COLOR));
					}
				}
			} else if (WorkstationIndex.isWorkingProfession(prof)) {
				lines.add(new HudLine(I18n.get("vld.hud.station_not_found"), ORANGE_COLOR));
			} else {
				lines.add(new HudLine(I18n.get("vld.hud.station_none"), MUTED_COLOR));
			}
		}

		LinkRecord bed = cfg.showBeds ? store.getBedLink(v.getUUID()) : null;
		if (bed != null) {
			double dist = v.position().distanceTo(Vec3.atCenterOf(bed.pos()));
			String txt = I18n.get(
				"vld.hud.bed_coords",
				bed.pos().getX(),
				bed.pos().getY(),
				bed.pos().getZ(),
				String.format(Locale.ROOT, "%.1f", dist)
			);
			lines.add(new HudLine(txt, CYAN_COLOR));
		}
		return lines;
	}

	private List<HudLine> buildWorkstationLines(ClientLevel level, BlockPos pos, BlockState state) {
		List<HudLine> lines = new ArrayList<>(4);
		ResourceKey<VillagerProfession> blockProf = WorkstationIndex.professionForBlock(state.getBlock());
		lines.add(new HudLine(WorkstationIndex.professionName(blockProf), TEXT_COLOR));

		List<LinkRecord> links = store.getJobLinksAt(pos);
		if (links.isEmpty()) {
			lines.add(new HudLine(I18n.get("vld.hud.no_known_link"), MUTED_COLOR));
			return lines;
		}
		if (links.size() == 1) {
			LinkRecord rec = links.getFirst();
			String key = rec.confidence() == Confidence.CONFIRMED ? "vld.hud.link_confirmed" : "vld.hud.link_probable";
			int color = rec.confidence() == Confidence.CONFIRMED ? GREEN_COLOR : YELLOW_COLOR;
			lines.add(new HudLine(I18n.get(key, stationSourceTag(rec.source())), color));
			lines.add(distanceToVillagerLine(level, rec, pos));
			if (rec.lastWorkedMs() > 0L) {
				lines.add(new HudLine(I18n.get("vld.hud.worked", formatElapsed(System.currentTimeMillis() - rec.lastWorkedMs())), MUTED_COLOR));
			}
			return lines;
		}

		lines.add(new HudLine(I18n.get("vld.hud.conflict", links.size()), RED_COLOR));
		double bestDist = Double.MAX_VALUE;
		for (LinkRecord rec : links) {
			if (level.getEntity(rec.villagerUuid()) instanceof Villager v) {
				bestDist = Math.min(bestDist, v.position().distanceTo(Vec3.atCenterOf(pos)));
			}
		}
		if (bestDist < Double.MAX_VALUE) {
			lines.add(new HudLine(I18n.get("vld.hud.nearest", String.format(Locale.ROOT, "%.1f", bestDist)), RED_COLOR));
		} else {
			lines.add(new HudLine(I18n.get("vld.hud.villagers_unloaded"), MUTED_COLOR));
		}
		return lines;
	}

	private List<HudLine> buildBedLines(ClientLevel level, BlockPos headPos) {
		List<HudLine> lines = new ArrayList<>(3);
		lines.add(new HudLine(I18n.get("vld.hud.bed_title"), CYAN_COLOR));
		LinkRecord rec = store.getBedLinkAt(headPos);
		if (cfg.professionFilter != null && (rec == null || !(level.getEntity(rec.villagerUuid()) instanceof Villager owner)
				|| !cfg.professionFilter.equals(LinkDetector.professionOf(owner)))) return List.of();
		if (rec == null) {
			lines.add(new HudLine(I18n.get("vld.hud.no_known_link"), MUTED_COLOR));
			return lines;
		}
		lines.add(new HudLine(I18n.get("vld.hud.link_confirmed_plain"), GREEN_COLOR));
		lines.add(distanceToVillagerLine(level, rec, headPos));
		return lines;
	}

	private static HudLine distanceToVillagerLine(ClientLevel level, LinkRecord rec, BlockPos pos) {
		if (level.getEntity(rec.villagerUuid()) instanceof Villager v) {
			double dist = v.position().distanceTo(Vec3.atCenterOf(pos));
			return new HudLine(I18n.get("vld.hud.villager_dist", String.format(Locale.ROOT, "%.1f", dist)), TEXT_COLOR);
		}
		return new HudLine(I18n.get("vld.hud.villager_unloaded"), MUTED_COLOR);
	}

	private static String formatElapsed(long ms) {
		long sec = Math.max(0L, ms / 1000L);
		if (sec < 10L) {
			return I18n.get("vld.hud.time_just_now");
		}
		if (sec < 60L) {
			return I18n.get("vld.hud.time_sec", sec);
		}
		long min = sec / 60L;
		if (min < 60L) {
			return I18n.get("vld.hud.time_min", min);
		}
		return I18n.get("vld.hud.time_hr_min", min / 60L, min % 60L);
	}

	private static String villagerSourceTag(Source source, Confidence conf) {
		return switch (source) {
			case SOUND -> I18n.get(conf == Confidence.CONFIRMED ? "vld.tag.sound" : "vld.tag.sound_maybe");
			case PROFESSION_CHANGE -> I18n.get(conf == Confidence.CONFIRMED ? "vld.tag.profession" : "vld.tag.profession_maybe");
			case HEURISTIC -> I18n.get(conf == Confidence.CONFIRMED ? "vld.tag.particles" : "vld.tag.likely");
			case SLEEP -> I18n.get("vld.tag.sleep");
		};
	}

	private static String stationSourceTag(Source source) {
		return switch (source) {
			case SOUND -> I18n.get("vld.tag.sound");
			case PROFESSION_CHANGE -> I18n.get("vld.tag.profession");
			case HEURISTIC -> I18n.get("vld.tag.particles");
			case SLEEP -> I18n.get("vld.tag.sleep");
		};
	}

	private static boolean isChunkLoaded(ClientLevel level, BlockPos pos) {
		return level.getChunkSource().hasChunk(
			SectionPos.blockToSectionCoord(pos.getX()),
			SectionPos.blockToSectionCoord(pos.getZ())
		);
	}
}
