package com.villagerlinkdetector;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import com.villagerlinkdetector.LinkStore.Confidence;
import com.villagerlinkdetector.LinkStore.LinkRecord;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.npc.villager.VillagerProfession;
import net.minecraft.world.phys.Vec3;

public final class VldCommands {
	private static final List<String> FILTER_SUGGESTIONS;

	static {
		List<String> list = new ArrayList<>();
		list.add("all");
		WorkstationIndex.PROFESSION_BLOCKS.keySet().stream()
			.map(k -> k.identifier().getPath())
			.sorted()
			.forEach(list::add);
		FILTER_SUGGESTIONS = List.copyOf(list);
	}

	private VldCommands() {
	}

	public static void register(
		CommandDispatcher<FabricClientCommandSource> dispatcher,
		WorkstationIndex index,
		LinkStore store,
		ModConfig cfg
	) {
		dispatcher.register(ClientCommands.literal("vld")
			.executes(ctx -> {
				ctx.getSource().sendFeedback(Component.translatable("vld.cmd.help"));
				return 1;
			})
			.then(ClientCommands.literal("stats")
				.executes(ctx -> executeStats(ctx.getSource(), index, store, cfg)))
			.then(ClientCommands.literal("clear")
				.then(ClientCommands.literal("probable")
					.executes(ctx -> {
						int n = store.clearProbable();
						ctx.getSource().sendFeedback(Component.translatable("vld.cmd.clear_probable", n));
						return n;
					}))
				.then(ClientCommands.literal("all")
					.executes(ctx -> {
						int n = store.clearAll();
						ctx.getSource().sendFeedback(Component.translatable("vld.cmd.clear_all", n));
						return n;
					}))
				.then(ClientCommands.literal("radius")
					.then(ClientCommands.argument("blocks", IntegerArgumentType.integer(1, 128))
						.executes(ctx -> {
							int r = IntegerArgumentType.getInteger(ctx, "blocks");
							FabricClientCommandSource src = ctx.getSource();
							int n = store.clearInRadius(src.getPosition(), r, src.getLevel());
							src.sendFeedback(Component.translatable("vld.msg.cleared_radius", r, n));
							return n;
						}))))
			.then(ClientCommands.literal("filter")
				.then(ClientCommands.argument("profession", StringArgumentType.word())
					.suggests((ctx, builder) -> suggestProfessions(builder))
					.executes(ctx -> executeFilter(ctx.getSource(), cfg, StringArgumentType.getString(ctx, "profession")))))
			.then(ClientCommands.literal("beds")
				.executes(ctx -> {
					cfg.showBeds = !cfg.showBeds;
					cfg.save();
					ctx.getSource().sendFeedback(Component.translatable(
						"vld.cmd.beds", Component.translatable(cfg.showBeds ? "vld.state.on" : "vld.state.off")));
					return 1;
				}))
			.then(ClientCommands.literal("stations")
				.executes(ctx -> {
					cfg.showWorkstations = !cfg.showWorkstations;
					cfg.save();
					ctx.getSource().sendFeedback(Component.translatable(
						"vld.cmd.stations", Component.translatable(cfg.showWorkstations ? "vld.state.on" : "vld.state.off")));
					return 1;
				}))
			.then(ClientCommands.literal("range")
				.then(ClientCommands.literal("sound")
					.executes(ctx -> {
						cfg.showSoundRange = !cfg.showSoundRange;
						cfg.save();
						ctx.getSource().sendFeedback(Component.translatable(
							"vld.cmd.range_sound", Component.translatable(cfg.showSoundRange ? "vld.state.on" : "vld.state.off")));
						return 1;
					}))
				.then(ClientCommands.literal("scan")
					.executes(ctx -> {
						cfg.showScanRange = !cfg.showScanRange;
						cfg.save();
						ctx.getSource().sendFeedback(Component.translatable(
							"vld.cmd.range_scan", Component.translatable(cfg.showScanRange ? "vld.state.on" : "vld.state.off")));
						return 1;
					})))
			.then(ClientCommands.literal("config")
				.executes(ctx -> {
					VillagerLinkDetector.requestOpenConfig();
					return 1;
				}))
		);
	}

	private static int executeStats(
		FabricClientCommandSource src,
		WorkstationIndex index,
		LinkStore store,
		ModConfig cfg
	) {
		ClientLevel level = src.getLevel();
		LocalPlayer player = src.getPlayer();
		if (level == null || player == null) {
			return 0;
		}

		double r = cfg.nearbyRadius;
		double r2 = r * r;
		Vec3 center = player.position();
		ResourceKey<VillagerProfession> filter = cfg.professionFilter;

		int villagersTotal = 0;
		int confirmed = 0;
		int probable = 0;
		int unboundVillagers = 0;
		for (Entity e : level.entitiesForRendering()) {
			if (!(e instanceof Villager v) || v.isDeadOrDying()) {
				continue;
			}
			if (v.position().distanceToSqr(center) > r2) {
				continue;
			}
			ResourceKey<VillagerProfession> prof = LinkDetector.professionOf(v);
			if (!WorkstationIndex.isWorkingProfession(prof)) {
				continue;
			}
			if (filter != null && !filter.equals(prof)) {
				continue;
			}
			villagersTotal++;
			LinkRecord rec = store.getJobLink(v.getUUID());
			if (rec == null) {
				unboundVillagers++;
			} else if (rec.confidence() == Confidence.CONFIRMED) {
				confirmed++;
			} else {
				probable++;
			}
		}

		List<BlockPos> stations = index.findInRadius(level, center, r, filter);
		int stationsUnlinked = 0;
		int conflicts = 0;
		for (BlockPos pos : stations) {
			int count = store.getJobLinksAt(pos).size();
			if (count == 0) {
				stationsUnlinked++;
			} else if (count > 1) {
				conflicts++;
			}
		}

		int nearbyBeds = 0;
		for (LinkRecord bed : store.allBedLinks()) {
			Entity owner = level.getEntity(bed.villagerUuid());
			if (filter != null && (!(owner instanceof Villager v) || !filter.equals(LinkDetector.professionOf(v)))) {
				continue;
			}
			boolean inRange = Vec3.atCenterOf(bed.pos()).distanceToSqr(center) <= r2
				|| (owner instanceof Villager v && v.position().distanceToSqr(center) <= r2);
			if (inRange) {
				nearbyBeds++;
			}
		}

		String filterLabel = filter == null ? I18n.get("vld.config.filter_all") : WorkstationIndex.professionName(filter);
		src.sendFeedback(Component.translatable(
			"vld.cmd.stats",
			cfg.nearbyRadius,
			villagersTotal,
			confirmed,
			probable,
			unboundVillagers,
			stations.size(),
			stationsUnlinked,
			conflicts,
			nearbyBeds,
			filterLabel
		));
		return 1;
	}

	private static CompletableFuture<Suggestions> suggestProfessions(SuggestionsBuilder builder) {
		String remaining = builder.getRemaining().toLowerCase(Locale.ROOT);
		for (String option : FILTER_SUGGESTIONS) {
			if (option.startsWith(remaining)) {
				builder.suggest(option);
			}
		}
		return builder.buildFuture();
	}

	private static int executeFilter(FabricClientCommandSource src, ModConfig cfg, String raw) {
		String arg = raw.toLowerCase(Locale.ROOT);
		if ("all".equals(arg)) {
			cfg.professionFilter = null;
			src.sendFeedback(Component.translatable("vld.cmd.filter_reset"));
			return 1;
		}
		for (ResourceKey<VillagerProfession> key : WorkstationIndex.PROFESSION_BLOCKS.keySet()) {
			if (key.identifier().getPath().equals(arg)) {
				cfg.professionFilter = key;
				src.sendFeedback(Component.translatable("vld.cmd.filter_set", WorkstationIndex.professionName(key)));
				return 1;
			}
		}
		src.sendError(Component.translatable("vld.cmd.filter_unknown", raw));
		return 0;
	}
}
