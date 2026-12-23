package com.villagerlinkdetector;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.villagerlinkdetector.LinkDetector.HijackHighlight;
import com.villagerlinkdetector.LinkStore.Confidence;
import com.villagerlinkdetector.LinkStore.LinkRecord;
import com.villagerlinkdetector.VillagerLinkDetector.DisplayMode;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.oit.OitPipelineSet;
import net.minecraft.client.renderer.rendertype.RenderSetup;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.npc.villager.VillagerProfession;
import net.minecraft.world.level.block.AbstractBedBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3f;

public final class LinkRenderer {
	private static final double SOUND_RANGE = 16.0;
	private static final double SCAN_RANGE = 48.0;

	private static final int RGB_CONFIRMED = 0x33FF55;
	private static final int RGB_CONFIRMED_DIM = 0x227733;
	private static final int RGB_PROBABLE = 0xFFDD33;
	private static final int RGB_PROBABLE_DIM = 0x887722;
	private static final int RGB_BED = 0x33DDFF;
	private static final int RGB_BED_DIM = 0x227799;
	private static final int RGB_CONFLICT = 0xFF3333;
	private static final int RGB_UNBOUND_STATION = 0xFF8822;
	private static final int RGB_UNBOUND_VILLAGER = 0xFF44AA;
	private static final int RGB_HIJACK = 0xFF55FF;
	private static final int RGB_SOUND_RING = 0x55EEFF;
	private static final int RGB_SCAN_RING = 0xFFBB33;

	private static final RenderPipeline LINES_PIPELINE = RenderPipelines.register(
		RenderPipeline.builder(RenderPipelines.LINES_SNIPPET)
			.withLocation(Identifier.fromNamespaceAndPath(VillagerLinkDetector.MOD_ID, "pipeline/lines_through_walls"))
			.withColorTargetState(new ColorTargetState(BlendFunction.TRANSLUCENT))
			.withDepthStencilState(Optional.empty())
			.build()
	);

	// OIT transparency mode dispatches blended CustomGeometry submits to drawFromBufferOit.
	private static final OitPipelineSet OIT_LINES_PIPELINE = RenderPipelines.register(
		OitPipelineSet.builder("vld_lines_through_walls", RenderPipeline.builder(RenderPipelines.OIT_LINES_SNIPPET))
			.withoutDepthTest()
			.build()
	);

	private static final RenderType LINES_RENDER_TYPE = RenderType.create(
		"vld_lines_through_walls",
		RenderSetup.builder(LINES_PIPELINE)
			.setOitPipelines(OIT_LINES_PIPELINE)
			.createRenderSetup()
	);

	private record Line(double x1, double y1, double z1, double x2, double y2, double z2, int argb, float width) {
	}

	private record Box(double minX, double minY, double minZ, double maxX, double maxY, double maxZ, int argb, float width) {
	}

	private record Snapshot(List<Line> lines, List<Box> boxes) {
		static final Snapshot EMPTY = new Snapshot(List.of(), List.of());
	}

	private final WorkstationIndex index;
	private final LinkStore store;
	private final LinkDetector detector;
	private final ModConfig cfg;
	private volatile Snapshot snapshot = Snapshot.EMPTY;

	public LinkRenderer(WorkstationIndex index, LinkStore store, LinkDetector detector, ModConfig cfg) {
		this.index = index;
		this.store = store;
		this.detector = detector;
		this.cfg = cfg;
	}

	public void extract(ClientLevel level, DeltaTracker deltaTracker) {
		Minecraft mc = Minecraft.getInstance();
		if (!VillagerLinkDetector.overlayEnabled || level == null || mc.player == null) {
			snapshot = Snapshot.EMPTY;
			return;
		}

		float pt = deltaTracker.getGameTimeDeltaPartialTick(false);
		List<Line> lines = new ArrayList<>();
		List<Box> boxes = new ArrayList<>();

		Villager hoveredVillager = mc.crosshairPickEntity instanceof Villager v ? v : null;
		BlockPos hoveredBlock = resolveHoveredBlock(mc, level, hoveredVillager);
		if (hoveredVillager != null && (!matchesFilter(LinkDetector.professionOf(hoveredVillager))
				|| (!cfg.showWorkstations && !cfg.showBeds))) hoveredVillager = null;
		DisplayMode mode = VillagerLinkDetector.mode;
		Vec3 playerPos = mc.player.getPosition(pt);

		if (mode == DisplayMode.TARGET_ONLY) {
			extractTargetOnly(level, pt, hoveredVillager, hoveredBlock, lines, boxes);
		} else if (mode == DisplayMode.ALL_NEARBY) {
			extractAllNearby(level, playerPos, pt, lines);
			extractHoverHighlights(level, pt, hoveredVillager, hoveredBlock, boxes);
		} else {
			extractConflictsAndUnbound(level, playerPos, pt, lines, boxes);
			extractHoverHighlights(level, pt, hoveredVillager, hoveredBlock, boxes);
		}

		extractHijacks(level, pt, lines, boxes);
		extractRings(playerPos, hoveredVillager, pt, lines);

		snapshot = lines.isEmpty() && boxes.isEmpty()
			? Snapshot.EMPTY
			: new Snapshot(List.copyOf(lines), List.copyOf(boxes));
	}

	public void collectSubmits(LevelRenderState levelState, SubmitNodeCollector collector, PoseStack poseStack) {
		Snapshot snap = snapshot;
		if (snap.lines().isEmpty() && snap.boxes().isEmpty()) {
			return;
		}

		Vec3 cam = levelState.cameraRenderState.pos;
		collector.submitCustomGeometry(poseStack, LINES_RENDER_TYPE, (pose, buf) -> {
			Vector3f normal = new Vector3f();
			for (Line line : snap.lines()) {
				emitSegment(
					pose, buf, normal,
					line.x1() - cam.x, line.y1() - cam.y, line.z1() - cam.z,
					line.x2() - cam.x, line.y2() - cam.y, line.z2() - cam.z,
					line.argb(), line.width()
				);
			}
			for (Box box : snap.boxes()) {
				emitBox(
					pose, buf, normal,
					box.minX() - cam.x, box.minY() - cam.y, box.minZ() - cam.z,
					box.maxX() - cam.x, box.maxY() - cam.y, box.maxZ() - cam.z,
					box.argb(), box.width()
				);
			}
		});
	}

	private void extractTargetOnly(
		ClientLevel level,
		float pt,
		Villager hoveredVillager,
		BlockPos hoveredBlock,
		List<Line> lines,
		List<Box> boxes
	) {
		float boxW = cfg.lineWidth + 0.5F;
		if (hoveredVillager != null) {
			LinkRecord job = cfg.showWorkstations ? store.getJobLink(hoveredVillager.getUUID()) : null;
			if (job != null && matchesFilter(job.profession())) {
				addVillagerLink(level, hoveredVillager, job, false, pt, lines);
				addBlockBox(job.pos(), linkColor(level, job, false), boxW, boxes);
			} else {
				job = null;
			}
			LinkRecord bed = (cfg.showBeds && matchesFilter(LinkDetector.professionOf(hoveredVillager)))
				? store.getBedLink(hoveredVillager.getUUID())
				: null;
			if (bed != null) {
				addVillagerLink(level, hoveredVillager, bed, true, pt, lines);
				addBlockBox(bed.pos(), linkColor(level, bed, true), boxW, boxes);
			}
			int boxColor = job != null
				? linkColor(level, job, false)
				: (bed != null ? linkColor(level, bed, true) : withAlpha(RGB_UNBOUND_VILLAGER, cfg.lineAlpha));
			addEntityBox(hoveredVillager, pt, boxColor, boxW, boxes);
			return;
		}

		if (hoveredBlock == null) {
			return;
		}
		List<LinkRecord> jobLinks = cfg.showWorkstations ? store.getJobLinksAt(hoveredBlock) : List.of();
		LinkRecord firstJob = null;
		for (LinkRecord rec : jobLinks) {
			if (!matchesFilter(rec.profession())) {
				continue;
			}
			if (firstJob == null) {
				firstJob = rec;
			}
			if (level.getEntity(rec.villagerUuid()) instanceof Villager v) {
				addVillagerLink(level, v, rec, false, pt, lines);
				addEntityBox(v, pt, linkColor(level, rec, false), boxW, boxes);
			}
		}
		LinkRecord bedLink = cfg.showBeds ? store.getBedLinkAt(hoveredBlock) : null;
		if (bedLink != null && level.getEntity(bedLink.villagerUuid()) instanceof Villager v && matchesFilter(LinkDetector.professionOf(v))) {
			addVillagerLink(level, v, bedLink, true, pt, lines);
			addEntityBox(v, pt, linkColor(level, bedLink, true), boxW, boxes);
		} else if (bedLink != null && cfg.professionFilter != null) {
			bedLink = null;
		}
		int blockColor = firstJob != null
			? linkColor(level, firstJob, false)
			: (bedLink != null ? linkColor(level, bedLink, true) : withAlpha(RGB_UNBOUND_STATION, cfg.lineAlpha));
		addBlockBox(hoveredBlock, blockColor, boxW, boxes);
	}

	private void extractAllNearby(ClientLevel level, Vec3 playerPos, float pt, List<Line> lines) {
		double r2 = (double) cfg.nearbyRadius * cfg.nearbyRadius;
		if (cfg.showWorkstations) {
			for (LinkRecord job : store.allJobLinks()) {
				if (!matchesFilter(job.profession())) {
					continue;
				}
				if (!(level.getEntity(job.villagerUuid()) instanceof Villager v)) {
					continue;
				}
				if (isOutsideRadius(v.position(), job.pos(), playerPos, r2)) {
					continue;
				}
				addVillagerLink(level, v, job, false, pt, lines);
			}
		}
		if (cfg.showBeds) {
			for (LinkRecord bed : store.allBedLinks()) {
				if (!(level.getEntity(bed.villagerUuid()) instanceof Villager v)) {
					continue;
				}
				if (!matchesFilter(LinkDetector.professionOf(v))) {
					continue;
				}
				if (isOutsideRadius(v.position(), bed.pos(), playerPos, r2)) {
					continue;
				}
				addVillagerLink(level, v, bed, true, pt, lines);
			}
		}
	}

	private void extractConflictsAndUnbound(
		ClientLevel level,
		Vec3 playerPos,
		float pt,
		List<Line> lines,
		List<Box> boxes
	) {
		double radius = cfg.nearbyRadius;
		double r2 = radius * radius;
		int conflictColor = withAlpha(RGB_CONFLICT, Math.min(1.0F, cfg.lineAlpha + 0.15F));
		float lineW = cfg.lineWidth + 0.5F;

		if (cfg.showWorkstations) {
			Set<BlockPos> conflictPositions = new HashSet<>();
			for (LinkRecord job : store.allJobLinks()) {
				if (!matchesFilter(job.profession())) {
					continue;
				}
				if (Vec3.atCenterOf(job.pos()).distanceToSqr(playerPos) > r2) {
					continue;
				}
				if (store.getJobLinksAt(job.pos()).size() > 1) {
					conflictPositions.add(job.pos());
				}
			}
			for (BlockPos pos : conflictPositions) {
				addBlockBox(pos, conflictColor, lineW, boxes);
				for (LinkRecord rec : store.getJobLinksAt(pos)) {
					if (level.getEntity(rec.villagerUuid()) instanceof Villager v) {
						Vec3 eye = v.getEyePosition(pt);
						Vec3 center = Vec3.atCenterOf(pos);
						lines.add(new Line(eye.x, eye.y, eye.z, center.x, center.y, center.z, conflictColor, lineW));
						addEntityBox(v, pt, conflictColor, cfg.lineWidth, boxes);
					}
				}
			}

			int unboundStationColor = withAlpha(RGB_UNBOUND_STATION, cfg.lineAlpha);
			for (BlockPos pos : index.findInRadius(level, playerPos, radius, cfg.professionFilter)) {
				if (!store.hasJobLinkAt(pos)) {
					addBlockBox(pos, unboundStationColor, cfg.lineWidth, boxes);
				}
			}

			int unboundVillagerColor = withAlpha(RGB_UNBOUND_VILLAGER, cfg.lineAlpha);
			for (Entity e : level.entitiesForRendering()) {
				if (!(e instanceof Villager v) || v.isDeadOrDying()) {
					continue;
				}
				if (v.position().distanceToSqr(playerPos) > r2) {
					continue;
				}
				ResourceKey<VillagerProfession> prof = LinkDetector.professionOf(v);
				if (WorkstationIndex.isWorkingProfession(prof) && matchesFilter(prof) && store.getJobLink(v.getUUID()) == null) {
					addEntityBox(v, pt, unboundVillagerColor, cfg.lineWidth, boxes);
				}
			}
		}
	}

	private void extractHoverHighlights(
		ClientLevel level,
		float pt,
		Villager hoveredVillager,
		BlockPos hoveredBlock,
		List<Box> boxes
	) {
		float boxW = cfg.lineWidth + 0.5F;
		if (hoveredVillager != null) {
			LinkRecord job = cfg.showWorkstations ? store.getJobLink(hoveredVillager.getUUID()) : null;
			if (job != null && matchesFilter(job.profession())) {
				addBlockBox(job.pos(), linkColor(level, job, false), boxW, boxes);
			} else {
				job = null;
			}
			LinkRecord bed = cfg.showBeds ? store.getBedLink(hoveredVillager.getUUID()) : null;
			if (bed != null) {
				addBlockBox(bed.pos(), linkColor(level, bed, true), boxW, boxes);
			}
			int boxColor = job != null
				? linkColor(level, job, false)
				: (bed != null ? linkColor(level, bed, true) : withAlpha(RGB_UNBOUND_VILLAGER, cfg.lineAlpha));
			addEntityBox(hoveredVillager, pt, boxColor, boxW, boxes);
			return;
		}
		if (hoveredBlock == null) {
			return;
		}
		List<LinkRecord> jobLinks = cfg.showWorkstations ? store.getJobLinksAt(hoveredBlock) : List.of();
		LinkRecord firstJob = null;
		for (LinkRecord rec : jobLinks) {
			if (!matchesFilter(rec.profession())) {
				continue;
			}
			if (firstJob == null) {
				firstJob = rec;
			}
			if (level.getEntity(rec.villagerUuid()) instanceof Villager v) {
				addEntityBox(v, pt, linkColor(level, rec, false), boxW, boxes);
			}
		}
		LinkRecord bedLink = cfg.showBeds ? store.getBedLinkAt(hoveredBlock) : null;
		if (bedLink != null && level.getEntity(bedLink.villagerUuid()) instanceof Villager v && matchesFilter(LinkDetector.professionOf(v))) {
			addEntityBox(v, pt, linkColor(level, bedLink, true), boxW, boxes);
		} else if (bedLink != null && cfg.professionFilter != null) {
			bedLink = null;
		}
		if (firstJob != null || bedLink != null) {
			int color = firstJob != null ? linkColor(level, firstJob, false) : linkColor(level, bedLink, true);
			addBlockBox(hoveredBlock, color, boxW, boxes);
		}
	}

	private void extractHijacks(ClientLevel level, float pt, List<Line> lines, List<Box> boxes) {
		if (!cfg.showHijackAlerts || !cfg.showWorkstations) return;
		List<HijackHighlight> active = detector.activeHijacks();
		if (active.isEmpty()) {
			return;
		}
		int color = withAlpha(RGB_HIJACK, 1.0F);
		float w = cfg.lineWidth + 1.5F;
		for (HijackHighlight h : active) {
			LinkRecord link = store.getJobLink(h.villagerUuid());
			if (link == null || !link.pos().equals(h.pos()) || !matchesFilter(link.profession())) continue;
			addBlockBox(h.pos(), color, w, boxes);
			if (level.getEntity(h.villagerUuid()) instanceof Villager v) {
				Vec3 eye = v.getEyePosition(pt);
				Vec3 center = Vec3.atCenterOf(h.pos());
				lines.add(new Line(eye.x, eye.y, eye.z, center.x, center.y, center.z, color, w));
				addEntityBox(v, pt, color, w, boxes);
			}
		}
	}

	private void extractRings(Vec3 playerPos, Villager hoveredVillager, float pt, List<Line> lines) {
		if (cfg.showSoundRange) {
			addCircle(playerPos, SOUND_RANGE, 48, withAlpha(RGB_SOUND_RING, cfg.lineAlpha * 0.65F), 1.3F, lines);
		}
		if (cfg.showScanRange) {
			Vec3 scanCenter = hoveredVillager != null ? hoveredVillager.getPosition(pt) : playerPos;
			addCircle(scanCenter, SCAN_RANGE, 64, withAlpha(RGB_SCAN_RING, cfg.lineAlpha * 0.55F), 1.3F, lines);
		}
	}

	private static void addCircle(Vec3 center, double radius, int segments, int argb, float width, List<Line> lines) {
		double y = center.y + 0.08;
		double step = (Math.PI * 2.0) / segments;
		double prevX = center.x + radius;
		double prevZ = center.z;
		for (int i = 1; i <= segments; i++) {
			double a = i * step;
			double nx = center.x + Math.cos(a) * radius;
			double nz = center.z + Math.sin(a) * radius;
			lines.add(new Line(prevX, y, prevZ, nx, y, nz, argb, width));
			prevX = nx;
			prevZ = nz;
		}
	}

	private boolean matchesFilter(ResourceKey<VillagerProfession> prof) {
		return cfg.professionFilter == null || cfg.professionFilter.equals(prof);
	}

	private BlockPos resolveHoveredBlock(Minecraft mc, ClientLevel level, Villager hoveredVillager) {
		if (hoveredVillager != null) {
			return null;
		}
		if (!(mc.hitResult instanceof BlockHitResult bhr) || bhr.getType() != HitResult.Type.BLOCK) {
			return null;
		}
		BlockPos pos = bhr.getBlockPos();
		BlockState state = level.getBlockState(pos);
		if (WorkstationIndex.isWorkstationState(state)) {
			return cfg.showWorkstations && matchesFilter(WorkstationIndex.professionForBlock(state.getBlock()))
				? pos.immutable() : null;
		}
		if (state.getBlock() instanceof AbstractBedBlock) {
			if (!cfg.showBeds) return null;
			BlockPos head = WorkstationIndex.resolveBedHeadPos(level, pos, state);
			if (head == null || cfg.professionFilter == null) return head;
			LinkRecord link = store.getBedLinkAt(head);
			return link != null && level.getEntity(link.villagerUuid()) instanceof Villager owner
				&& matchesFilter(LinkDetector.professionOf(owner)) ? head : null;
		}
		return null;
	}

	private void addVillagerLink(ClientLevel level, Villager v, LinkRecord rec, boolean bed, float pt, List<Line> lines) {
		Vec3 eye = v.getEyePosition(pt);
		Vec3 target = Vec3.atCenterOf(rec.pos());
		lines.add(new Line(eye.x, eye.y, eye.z, target.x, target.y, target.z, linkColor(level, rec, bed), cfg.lineWidth));
	}

	private static void addBlockBox(BlockPos pos, int argb, float width, List<Box> boxes) {
		boxes.add(new Box(pos.getX(), pos.getY(), pos.getZ(), pos.getX() + 1.0, pos.getY() + 1.0, pos.getZ() + 1.0, argb, width));
	}

	private static void addEntityBox(Entity e, float pt, int argb, float width, List<Box> boxes) {
		Vec3 interp = e.getPosition(pt);
		AABB bb = e.getBoundingBox().move(interp.x - e.getX(), interp.y - e.getY(), interp.z - e.getZ());
		boxes.add(new Box(bb.minX, bb.minY, bb.minZ, bb.maxX, bb.maxY, bb.maxZ, argb, width));
	}

	private int linkColor(ClientLevel level, LinkRecord rec, boolean bed) {
		boolean loaded = level.getChunkSource().hasChunk(
			SectionPos.blockToSectionCoord(rec.pos().getX()),
			SectionPos.blockToSectionCoord(rec.pos().getZ())
		);
		float alpha = loaded ? cfg.lineAlpha : cfg.lineAlpha * 0.45F;
		if (bed) {
			return withAlpha(loaded ? RGB_BED : RGB_BED_DIM, alpha);
		}
		if (rec.confidence() == Confidence.CONFIRMED) {
			return withAlpha(loaded ? RGB_CONFIRMED : RGB_CONFIRMED_DIM, alpha);
		}
		return withAlpha(loaded ? RGB_PROBABLE : RGB_PROBABLE_DIM, alpha);
	}

	private static int withAlpha(int rgb, float alpha) {
		int a = Math.max(0, Math.min(255, Math.round(alpha * 255.0F)));
		return (a << 24) | (rgb & 0x00FFFFFF);
	}

	private static boolean isOutsideRadius(Vec3 villagerPos, BlockPos blockPos, Vec3 playerPos, double r2) {
		return villagerPos.distanceToSqr(playerPos) > r2
			&& Vec3.atCenterOf(blockPos).distanceToSqr(playerPos) > r2;
	}

	private static void emitBox(
		PoseStack.Pose pose,
		VertexConsumer buf,
		Vector3f normal,
		double minX,
		double minY,
		double minZ,
		double maxX,
		double maxY,
		double maxZ,
		int argb,
		float width
	) {
		emitSegment(pose, buf, normal, minX, minY, minZ, maxX, minY, minZ, argb, width);
		emitSegment(pose, buf, normal, maxX, minY, minZ, maxX, minY, maxZ, argb, width);
		emitSegment(pose, buf, normal, maxX, minY, maxZ, minX, minY, maxZ, argb, width);
		emitSegment(pose, buf, normal, minX, minY, maxZ, minX, minY, minZ, argb, width);

		emitSegment(pose, buf, normal, minX, maxY, minZ, maxX, maxY, minZ, argb, width);
		emitSegment(pose, buf, normal, maxX, maxY, minZ, maxX, maxY, maxZ, argb, width);
		emitSegment(pose, buf, normal, maxX, maxY, maxZ, minX, maxY, maxZ, argb, width);
		emitSegment(pose, buf, normal, minX, maxY, maxZ, minX, maxY, minZ, argb, width);

		emitSegment(pose, buf, normal, minX, minY, minZ, minX, maxY, minZ, argb, width);
		emitSegment(pose, buf, normal, maxX, minY, minZ, maxX, maxY, minZ, argb, width);
		emitSegment(pose, buf, normal, maxX, minY, maxZ, maxX, maxY, maxZ, argb, width);
		emitSegment(pose, buf, normal, minX, minY, maxZ, minX, maxY, maxZ, argb, width);
	}

	private static void emitSegment(
		PoseStack.Pose pose,
		VertexConsumer buf,
		Vector3f normal,
		double x1,
		double y1,
		double z1,
		double x2,
		double y2,
		double z2,
		int argb,
		float width
	) {
		float nx = (float) (x2 - x1);
		float ny = (float) (y2 - y1);
		float nz = (float) (z2 - z1);
		float lenSq = nx * nx + ny * ny + nz * nz;
		if (lenSq < 1e-12F) {
			normal.set(0.0F, 1.0F, 0.0F);
		} else {
			normal.set(nx, ny, nz).normalize();
		}
		buf.addVertex(pose, (float) x1, (float) y1, (float) z1).setColor(argb).setNormal(pose, normal).setLineWidth(width);
		buf.addVertex(pose, (float) x2, (float) y2, (float) z2).setColor(argb).setNormal(pose, normal).setLineWidth(width);
	}
}
