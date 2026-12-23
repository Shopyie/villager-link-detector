package com.villagerlinkdetector;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.npc.villager.VillagerProfession;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.AbstractBedBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.phys.Vec3;

public final class WorkstationIndex {
	public static final Map<ResourceKey<VillagerProfession>, Set<Block>> PROFESSION_BLOCKS = Map.ofEntries(
		Map.entry(VillagerProfession.ARMORER, Set.of(Blocks.BLAST_FURNACE)),
		Map.entry(VillagerProfession.BUTCHER, Set.of(Blocks.SMOKER)),
		Map.entry(VillagerProfession.CARTOGRAPHER, Set.of(Blocks.CARTOGRAPHY_TABLE)),
		Map.entry(VillagerProfession.CLERIC, Set.of(Blocks.BREWING_STAND)),
		Map.entry(VillagerProfession.FARMER, Set.of(Blocks.COMPOSTER)),
		Map.entry(VillagerProfession.FISHERMAN, Set.of(Blocks.BARREL)),
		Map.entry(VillagerProfession.FLETCHER, Set.of(Blocks.FLETCHING_TABLE)),
		Map.entry(VillagerProfession.LEATHERWORKER, Set.of(
			Blocks.CAULDRON, Blocks.WATER_CAULDRON, Blocks.LAVA_CAULDRON, Blocks.POWDER_SNOW_CAULDRON
		)),
		Map.entry(VillagerProfession.LIBRARIAN, Set.of(Blocks.LECTERN)),
		Map.entry(VillagerProfession.MASON, Set.of(Blocks.STONECUTTER)),
		Map.entry(VillagerProfession.SHEPHERD, Set.of(Blocks.LOOM)),
		Map.entry(VillagerProfession.TOOLSMITH, Set.of(Blocks.SMITHING_TABLE)),
		Map.entry(VillagerProfession.WEAPONSMITH, Set.of(Blocks.GRINDSTONE))
	);

	private static final Map<Block, ResourceKey<VillagerProfession>> BLOCK_TO_PROFESSION;

	static {
		Map<Block, ResourceKey<VillagerProfession>> map = new HashMap<>();
		for (var entry : PROFESSION_BLOCKS.entrySet()) {
			for (Block block : entry.getValue()) {
				map.put(block, entry.getKey());
			}
		}
		BLOCK_TO_PROFESSION = Map.copyOf(map);
	}

	private static final Map<SoundEvent, ResourceKey<VillagerProfession>> SOUND_TO_PROFESSION = Map.ofEntries(
		Map.entry(SoundEvents.VILLAGER_WORK_ARMORER, VillagerProfession.ARMORER),
		Map.entry(SoundEvents.VILLAGER_WORK_BUTCHER, VillagerProfession.BUTCHER),
		Map.entry(SoundEvents.VILLAGER_WORK_CARTOGRAPHER, VillagerProfession.CARTOGRAPHER),
		Map.entry(SoundEvents.VILLAGER_WORK_CLERIC, VillagerProfession.CLERIC),
		Map.entry(SoundEvents.VILLAGER_WORK_FARMER, VillagerProfession.FARMER),
		Map.entry(SoundEvents.VILLAGER_WORK_FISHERMAN, VillagerProfession.FISHERMAN),
		Map.entry(SoundEvents.VILLAGER_WORK_FLETCHER, VillagerProfession.FLETCHER),
		Map.entry(SoundEvents.VILLAGER_WORK_LEATHERWORKER, VillagerProfession.LEATHERWORKER),
		Map.entry(SoundEvents.VILLAGER_WORK_LIBRARIAN, VillagerProfession.LIBRARIAN),
		Map.entry(SoundEvents.VILLAGER_WORK_MASON, VillagerProfession.MASON),
		Map.entry(SoundEvents.VILLAGER_WORK_SHEPHERD, VillagerProfession.SHEPHERD),
		Map.entry(SoundEvents.VILLAGER_WORK_TOOLSMITH, VillagerProfession.TOOLSMITH),
		Map.entry(SoundEvents.VILLAGER_WORK_WEAPONSMITH, VillagerProfession.WEAPONSMITH)
	);

	private final Map<ChunkPos, Set<BlockPos>> byChunk = new ConcurrentHashMap<>();

	public static boolean isWorkstationState(BlockState state) {
		return BLOCK_TO_PROFESSION.containsKey(state.getBlock());
	}

	public static boolean isMatchingBlock(BlockState state, ResourceKey<VillagerProfession> prof) {
		if (prof == null) {
			return false;
		}
		Set<Block> blocks = PROFESSION_BLOCKS.get(prof);
		return blocks != null && blocks.contains(state.getBlock());
	}

	public static ResourceKey<VillagerProfession> professionForBlock(Block block) {
		return BLOCK_TO_PROFESSION.get(block);
	}

	public static ResourceKey<VillagerProfession> professionForSound(SoundEvent sound) {
		return SOUND_TO_PROFESSION.get(sound);
	}

	public static boolean isWorkingProfession(ResourceKey<VillagerProfession> prof) {
		return prof != null && PROFESSION_BLOCKS.containsKey(prof);
	}

	public static String professionName(ResourceKey<VillagerProfession> prof) {
		if (prof == null) {
			return "-";
		}
		VillagerProfession value = BuiltInRegistries.VILLAGER_PROFESSION.getValue(prof);
		return value != null ? value.name().getString() : prof.identifier().getPath();
	}

	public static boolean isBedHead(BlockState state) {
		return state.getBlock() instanceof AbstractBedBlock && state.getValue(AbstractBedBlock.PART) == BedPart.HEAD;
	}

	public static BlockPos resolveBedHeadPos(ClientLevel level, BlockPos pos, BlockState state) {
		if (!(state.getBlock() instanceof AbstractBedBlock)) {
			return null;
		}
		if (state.getValue(AbstractBedBlock.PART) == BedPart.HEAD) {
			return pos.immutable();
		}
		BlockPos headPos = pos.relative(AbstractBedBlock.getConnectedDirection(state));
		if (level.getChunkSource().hasChunk(SectionPos.blockToSectionCoord(headPos.getX()), SectionPos.blockToSectionCoord(headPos.getZ()))) {
			BlockState headState = level.getBlockState(headPos);
			if (!isBedHead(headState) || !headPos.relative(AbstractBedBlock.getConnectedDirection(headState)).equals(pos)) {
				return null;
			}
		}
		return headPos.immutable();
	}

	public void onChunkLoad(LevelChunk chunk) {
		ChunkPos cp = chunk.getPos();
		int baseX = cp.getMinBlockX();
		int baseZ = cp.getMinBlockZ();
		LevelChunkSection[] sections = chunk.getSections();
		Set<BlockPos> found = null;

		for (int i = 0; i < sections.length; i++) {
			LevelChunkSection sec = sections[i];
			if (sec == null || sec.hasOnlyAir() || !sec.getStates().maybeHas(WorkstationIndex::isWorkstationState)) {
				continue;
			}
			int baseY = chunk.getSectionYFromSectionIndex(i) << 4;
			for (int y = 0; y < 16; y++) {
				for (int z = 0; z < 16; z++) {
					for (int x = 0; x < 16; x++) {
						if (isWorkstationState(sec.getBlockState(x, y, z))) {
							if (found == null) {
								found = ConcurrentHashMap.newKeySet();
							}
							found.add(new BlockPos(baseX + x, baseY + y, baseZ + z));
						}
					}
				}
			}
		}

		if (found != null) {
			byChunk.put(cp, found);
		} else {
			byChunk.remove(cp);
		}
	}

	public void onChunkUnload(ChunkPos cp) {
		byChunk.remove(cp);
	}

	public boolean onBlockUpdate(BlockPos pos, BlockState state) {
		// Section block updates reuse a MutableBlockPos across callbacks.
		BlockPos imm = pos.immutable();
		ChunkPos cp = ChunkPos.containing(imm);
		if (isWorkstationState(state)) {
			return byChunk.computeIfAbsent(cp, k -> ConcurrentHashMap.newKeySet()).add(imm);
		}
		Set<BlockPos> set = byChunk.get(cp);
		if (set != null) {
			set.remove(imm);
			if (set.isEmpty()) {
				byChunk.remove(cp, set);
			}
		}
		return false;
	}

	public List<BlockPos> findInRadius(ClientLevel level, Vec3 center, double radius, ResourceKey<VillagerProfession> prof) {
		int minCx = SectionPos.blockToSectionCoord(Mth.floor(center.x - radius));
		int maxCx = SectionPos.blockToSectionCoord(Mth.floor(center.x + radius));
		int minCz = SectionPos.blockToSectionCoord(Mth.floor(center.z - radius));
		int maxCz = SectionPos.blockToSectionCoord(Mth.floor(center.z + radius));
		double r2 = radius * radius;
		List<BlockPos> res = new ArrayList<>();

		for (int cx = minCx; cx <= maxCx; cx++) {
			for (int cz = minCz; cz <= maxCz; cz++) {
				if (!level.getChunkSource().hasChunk(cx, cz)) {
					continue;
				}
				Set<BlockPos> set = byChunk.get(new ChunkPos(cx, cz));
				if (set == null || set.isEmpty()) {
					continue;
				}
				for (BlockPos pos : set) {
					double dx = (pos.getX() + 0.5) - center.x;
					double dy = (pos.getY() + 0.5) - center.y;
					double dz = (pos.getZ() + 0.5) - center.z;
					if (dx * dx + dy * dy + dz * dz > r2) {
						continue;
					}
					if (prof == null || isMatchingBlock(level.getBlockState(pos), prof)) {
						res.add(pos);
					}
				}
			}
		}
		return res;
	}

	public List<BlockPos> allInRadius(ClientLevel level, Vec3 center, double radius) {
		return findInRadius(level, center, radius, null);
	}

	public void clear() {
		byChunk.clear();
	}
}
