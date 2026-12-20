package dev.nimbusclouds.test;

import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.client.CloudStatus;
import net.minecraft.client.gui.screens.Screen;

/**
 * Flies around a fresh world and takes screenshots of the clouds in different conditions.
 * It fails if the game logs an error from the cloud renderer (it falls back to vanilla clouds).
 */
public class CloudScreenshotTest implements FabricClientGameTest {
	@Override
	public void runTest(ClientGameTestContext context) {
		// The test harness starts with clouds switched off.
		context.runOnClient(mc -> mc.options.cloudStatus().set(CloudStatus.FANCY));
		// No vanilla fog (the F3 debug toggle): it would hide and tint what the screenshots compare.
		context.runOnClient(mc -> {
			if (net.minecraft.client.renderer.fog.FogRenderer.toggleFog()) {
				net.minecraft.client.renderer.fog.FogRenderer.toggleFog();
			}
		});
		// The weather as the server sends it, and no overcast spells, so the scenes stay comparable;
		// NIMBUS_FOCUS=weather turns both on for itself.
		setFlag(context, "smoothWeather", false);
		setConfig(context, "overcastDays", 0.0);
		// NIMBUS_FOCUS=weather: rain coming in and clearing up, and an overcast sky.
		if ("weather".equals(System.getenv("NIMBUS_FOCUS")) || "lightning".equals(System.getenv("NIMBUS_FOCUS"))) {
			weatherShots(context);
			return;
		}

		// NIMBUS_FOCUS=dry needs real biomes: it makes its own (normal) world.
		if ("dry".equals(System.getenv("NIMBUS_FOCUS"))) {
			dryShots(context);
			return;
		}

		// NIMBUS_FOCUS=precip: rain strengths, snow in cold biomes, the rain seen from afar, and fog at other hours.
		if ("precip".equals(System.getenv("NIMBUS_FOCUS"))) {
			precipShots(context);
			return;
		}

		// NIMBUS_FOCUS=userworld: a copy of a real save (NIMBUS_USER_WORLD, its folder; the original is never
		// touched) seen from NIMBUS_USER_POS="x y z yaw pitch", now and as before the ground map.
		if ("userworld".equals(System.getenv("NIMBUS_FOCUS"))) {
			userWorldShots(context);
			return;
		}

		// NIMBUS_FOCUS=mountains: clouds among tall mountains and over far terrain (run with -Pcompat=srtg).
		if ("mountains".equals(System.getenv("NIMBUS_FOCUS"))) {
			mountainShots(context);
			return;
		}

		// NIMBUS_FOCUS=readme: views of a normal world for the README, from a few places to pick from.
		if ("readme".equals(System.getenv("NIMBUS_FOCUS"))) {
			readmeShots(context);
			return;
		}

		// NIMBUS_FOCUS=iris: the clouds under Iris shader packs (run with -Pcompat=iris, see IrisShots).
		if ("iris".equals(System.getenv("NIMBUS_FOCUS"))) {
			IrisShots.run(context);
			return;
		}

		// NIMBUS_FOCUS=fog: the volumetric fog over a swamp, a river and a desert (a normal world too).
		if ("fog".equals(System.getenv("NIMBUS_FOCUS"))) {
			fogShots(context);
			return;
		}

		try (TestSingleplayerContext world = context.worldBuilder().create()) {
			world.getConnection().waitForChunksRender();
			world.getServer().runCommand("gamerule advance_time false");
			world.getServer().runCommand("gamemode spectator @a");
			world.getServer().runCommand("weather clear");
			// The scenes are framed for the vanilla cloud height.
			setInt(context, "heightOffset", 0);

			// NIMBUS_FOCUS=1 runs only the storm-base and terrain-cut shots, for quick iteration.
			if (System.getenv("NIMBUS_FOCUS") != null) {
				focusShots(context, world);
				return;
			}

			shot(context, world, "time set 3000", "tp @a 0 160 0 -60 -20", "1_day_below");
			shot(context, world, "time set 6000", "tp @a 0 300 0 -60 20", "2_noon_above");
			shot(context, world, "time set 12000", "tp @a 0 170 0 90 -18", "3_sunset_below");
			shot(context, world, "time set 11000", "tp @a 0 300 0 90 8", "4a_afternoon_above");
			shot(context, world, "time set 12000", "tp @a 0 330 0 90 12", "4_sunset_above");
			shot(context, world, "time set 6000", "tp @a 0 340 0 -60 -40", "4b_upper_noon");
			shot(context, world, "time set 12600", "tp @a 0 340 0 90 -25", "4c_upper_twilight");
			shot(context, world, "time set 18000", "tp @a 0 170 0 -60 -20", "5_night");
			shot(context, world, "time set 6000", "tp @a 0 230 0 -60 0", "6_level");
			// Distant clouds: the coarse mesh carries the deck to the horizon; without it the sky ends at the cloud range.
			shot(context, world, "time set 6000", "tp @a 0 420 0 -60 6", "6d_far");
			setInt(context, "farDistance", 0);
			shot(context, world, "time set 6000", "tp @a 0 420 0 -60 6", "6e_far_off");
			setInt(context, "farDistance", 4096);
			// Sky light dims under the clouds (visual only); compare with the effect off.
			shot(context, world, "time set 6000", "tp @a 0 -58 0 -60 -10", "6f_ground_shade");
			setFlag(context, "cloudShade", false);
			context.waitTicks(60);
			shot(context, world, "time set 6000", "tp @a 0 -58 0 -60 -10", "6g_ground_shade_off");
			setFlag(context, "cloudShade", true);
			// Cloud shadows on the ground are on in the shot above; here without them.
			setFlag(context, "cloudShadows", false);
			shot(context, world, "time set 6000", "tp @a 0 -58 0 -60 -10", "6g2_ground_shadows_off");
			setFlag(context, "cloudShadows", true);

			// Local weather: clear sky, standing under a storm cell. It rains there and nowhere else.
			setConfig(context, "stormFrequency", 1.0);
			shot(context, world, "time set 6000", "tp @a 0 300 0 -60 20", "6h0_storms");
			int[] storm = findRain(context);
			if (storm == null) {
				System.out.println("[nimbus-test] no storm cell found for the local-rain shot");
			} else {
				System.out.println("[nimbus-test] storm cell at " + storm[0] + "," + storm[1]);
				String tp = "tp @a " + storm[0] + " -58 " + storm[1] + " -60 -4";
				shot(context, world, "time set 6000", tp, "6h_local_rain");
				context.waitTicks(100);
				shot(context, world, "time set 6000", tp, "6i_local_rain_later");
			}
			// Giant cumulonimbus: seen from afar at sunset (sun behind it and behind us), from under it and from above.
			double[] giant = findGiant(context);
			if (giant == null) {
				System.out.println("[nimbus-test] no giant cumulonimbus found");
			} else {
				int gx = (int) giant[0];
				int gz = (int) giant[1];
				System.out.printf("[nimbus-test] giant at %d,%d height=%.0f tower=%.0f anvil=%.0f%n", gx, gz, giant[2], giant[3], giant[4]);
				// Fewer low clouds in the way, as on the evening of a summer storm.
				setConfig(context, "coverage", 0.3);
				shot(context, world, "time set 12000", "tp @a " + (gx + 3200) + " 120 " + gz + " 90 -14", "6j_giant_sunset_backlit");
				shot(context, world, "time set 12000", "tp @a " + (gx - 3200) + " 120 " + gz + " -90 -14", "6k_giant_sunset_lit");
				shot(context, world, "time set 6000", "tp @a " + (gx - 3200) + " 120 " + gz + " -90 -14", "6l_giant_noon");
				setConfig(context, "coverage", 0.5);
				shot(context, world, "time set 6000", "tp @a " + gx + " 90 " + gz + " -60 -60", "6m_giant_below");
				shot(context, world, "time set 6000", "tp @a " + (gx - 1800) + " 1400 " + gz + " -90 20", "6n_giant_above");
			}
			// Distant rain: curtains under the storms around, seen from the ground; then without them.
			setConfig(context, "stormFrequency", 0.6);
			setConfig(context, "coverage", 0.4);
			context.waitTicks(200);
			shot(context, world, "time set 6000", "tp @a 0 -50 0 -60 -6", "6o_distant_rain");
			shot(context, world, "time set 12000", "tp @a 0 -50 0 90 -6", "6p_distant_rain_sunset");
			shot(context, world, "time set 12000", "tp @a 0 -50 0 -90 -6", "6q_distant_rain_sunset_east");
			setFlag(context, "distantRain", false);
			context.waitTicks(60);
			shot(context, world, "time set 6000", "tp @a 0 -50 0 -60 -6", "6r_distant_rain_off");
			setFlag(context, "distantRain", true);
			setConfig(context, "coverage", 0.5);
			setConfig(context, "stormFrequency", 0.35);
			// Shape steps: frames every 2 ticks across a step boundary, with the morph and without it.
			morphBurst(context, world, "m_on");
			setMorph(context, false);
			morphBurst(context, world, "m_off");
			setMorph(context, true);
			// Same spot seen from straight above, 30 s apart: columns drift with their local wind.
			shot(context, world, "time set 6000", "tp @a 0 480 0 0 90", "6b_top_t0");
			context.waitTicks(500);
			shot(context, world, "time set 6000", "tp @a 0 480 0 0 90", "6c_top_t30s");

			// Terrain: a tower far taller than the clouds (they part around it) and a hill reaching
			// into the cloud layer (the deck climbs over it). Base of the clouds is at about y=192.
			// /forceload takes at most 256 chunks at a time.
			world.getServer().runCommand("forceload add 48 -32 112 32");
			world.getServer().runCommand("forceload add -184 -80 -24 80");
			fill(world, 56, -64, -24, 104, 320, 24, "stone");
			for (int y = -64; y <= 216; y += 8) {
				int half = y < 100 ? 72 : 72 - (y - 100) * 64 / 116;
				fill(world, -104 - half, y, -half, -104 + half, Math.min(216, y + 7), half, "grass_block");
			}

			// Fly past both so the client loads (and remembers) all their chunks.
			world.getServer().runCommand("tp @a -104 250 0");
			context.waitTicks(80);
			world.getServer().runCommand("tp @a 80 250 0");
			context.waitTicks(80);
			setConfig(context, "coverage", 0.65);
			// Changed chunks ease into the clouds over 20 s, then the next rebuild picks them up.
			context.waitTicks(560);
			terrainShots(context, world, "");
			setFlag(context, "terrainInteraction", false);
			terrainShots(context, world, "_off");
			setFlag(context, "terrainInteraction", true);
			// Improved transparency (OIT): the game blends the clouds into the frame its own way.
			setImprovedTransparency(context, true);
			context.waitTicks(20);
			shot(context, world, "time set 3000", "tp @a 0 160 0 -60 -20", "1_day_below_oit");
			shot(context, world, "time set 12000", "tp @a 0 170 0 90 -18", "3_sunset_below_oit");
			shot(context, world, "time set 6000", "tp @a 0 230 0 -60 0", "6_level_oit");
			terrainShots(context, world, "_oit");
			setImprovedTransparency(context, false);
			setConfig(context, "coverage", 0.5);

			world.getServer().runCommand("weather thunder");
			context.waitTicks(200);
			shot(context, world, "time set 6000", "tp @a 0 150 0 -60 -15", "7_thunder_below");
			shot(context, world, "time set 6000", "tp @a 0 400 0 -60 25", "8_thunder_above");

			// Worst case for the wind field: everything at maximum. The log must show J > 0.
			setConfig(context, "windVariation", 1.0);
			setConfig(context, "convergence", 1.0);
			shot(context, world, "time set 6000", "tp @a 0 480 0 0 90", "8b_top_max_wind");

			context.setScreen(CloudScreenshotTest::configScreen);
			context.waitTicks(5);
			context.takeScreenshot("9_config_screen");
			// In a small window the list scrolls; the rest of the options must be reachable.
			context.runOnClient(mc -> mc.gui.screen().mouseScrolled(mc.getWindow().getGuiScaledWidth() / 2.0, 100.0, 0.0, -20.0));
			context.waitTicks(2);
			context.takeScreenshot("9b_config_screen_scrolled");
			context.setScreen(() -> null);
		}
	}

	/**
	 * The edge of a desert in a normal world: the clouds should thin out over the dry side. Seen from
	 * above and from the ground, with dry biomes clearing the sky and without, plus top-down maps.
	 */
	private static void dryShots(ClientGameTestContext context) {
		try (TestSingleplayerContext world = context.worldBuilder()
			.setUseConsistentSettings(false)
			.adjustSettings(s -> {
				s.setWorldType(s.getNormalPresetList().getFirst());
				s.setSeed("nimbus-dry");
				s.setAllowCommands(true);
			})
			.create()) {
			world.getConnection().waitForChunksRender();
			world.getServer().runCommand("gamerule advance_time false");
			world.getServer().runCommand("gamemode spectator @a");
			world.getServer().runCommand("weather clear");
			setInt(context, "heightOffset", 0);
			setConfig(context, "coverage", 0.6);
			// The nearest desert, then its edge on our side: the first sample towards it that is desert.
			int[] edge = world.getServer().computeOnServer(server -> {
				net.minecraft.server.level.ServerLevel level = server.overworld();
				var found = level.findClosestBiome3d(
					b -> b.is(net.minecraft.world.level.biome.Biomes.DESERT), net.minecraft.core.BlockPos.ZERO, 6400, 32, 64
				);
				if (found == null) {
					return null;
				}

				net.minecraft.core.BlockPos p = found.getFirst();
				return new int[]{p.getX(), p.getZ()};
			});
			if (edge == null) {
				System.out.println("[nimbus-test] no desert near spawn");
				return;
			}

			int x = edge[0];
			int z = edge[1];
			// Looking from the wet side towards the desert.
			double toward = Math.toDegrees(Math.atan2(z, x)) - 90.0;
			int yaw = (int) Math.round(toward);
			int backX = x - (int) Math.round(Math.cos(Math.atan2(z, x)) * 900);
			int backZ = z - (int) Math.round(Math.sin(Math.atan2(z, x)) * 900);
			System.out.printf("[nimbus-test] desert edge at %d,%d yaw=%d%n", x, z, yaw);
			world.getServer().runCommand("tp @a " + x + " 400 " + z);
			context.waitTicks(200);
			for (int pass = 0; pass < 2; pass++) {
				String suffix = pass == 0 ? "" : "_off";
				setConfig(context, "dryBiomes", pass == 0 ? 0.85 : 0.0);
				context.waitTicks(100);
				farShot(context, world, "tp @a " + backX + " 520 " + backZ + " " + yaw + " 25", "d1_dry_edge_above" + suffix);
				farShot(context, world, "tp @a " + backX + " 90 " + backZ + " " + yaw + " -8", "d2_dry_edge_ground" + suffix);
				farShot(context, world, "tp @a " + x + " 2400 " + z + " " + yaw + " 90", "d3_dry_edge_top" + suffix);
				world.getServer().runCommand("tp @a " + x + " 400 " + z);
				context.waitTicks(120);
				int mx = x - 1024;
				int mz = z - 1024;
				context.runOnClient(mc -> {
					try {
						Class<?> c = Class.forName("dev.nimbusclouds.client.render.NimbusCloudRenderer");
						Object instance = c.getField("INSTANCE").get(null);
						java.nio.file.Path dir = mc.gameDirectory.toPath().resolve("screenshots");
						java.nio.file.Files.createDirectories(dir);
						c.getMethod("writeTopMap", java.nio.file.Path.class, int.class, int.class, int.class)
							.invoke(instance, dir.resolve("d4_dry_map" + suffix + ".png"), mx, mz, 2048);
					} catch (ReflectiveOperationException | java.io.IOException e) {
						throw new RuntimeException(e);
					}
				});
			}

			setConfig(context, "dryBiomes", 0.85);
			setConfig(context, "coverage", 0.5);
		}
	}

	// ---- Volumetric fog ----

	/**
	 * The volumetric fog in a normal world: a swamp and a river at dawn, at noon and at night, with the
	 * fog on and off, a valley seen from above, and a desert at dawn, where there must be none.
	 */
	/**
	 * The README's pictures: a normal world with everything on (shadows, fog, dry biomes), the same
	 * views from four places so the best framed one can be picked. No chat on screen.
	 */
	private static void readmeShots(ClientGameTestContext context) {
		try (TestSingleplayerContext world = context.worldBuilder()
			.setUseConsistentSettings(false)
			.adjustSettings(s -> {
				s.setWorldType(s.getNormalPresetList().getFirst());
				s.setSeed("nimbus-readme");
				s.setAllowCommands(true);
			})
			.create()) {
			world.getConnection().waitForChunksRender();
			world.getServer().runCommand("gamerule advance_time false");
			world.getServer().runCommand("gamerule send_command_feedback false");
			world.getServer().runCommand("gamemode spectator @a");
			world.getServer().runCommand("weather clear");
			context.runOnClient(mc -> mc.options.renderDistance().set(12));
			String[] biomes = {"plains", "forest", "meadow", "cherry_grove", "savanna"};
			for (int p = 0; p < biomes.length; p++) {
				String biome = biomes[p];
				int[] place = world.getServer().computeOnServer(server -> {
					var found = server.overworld().findClosestBiome3d(
						b -> b.unwrapKey().map(k -> k.identifier().getPath().equals(biome)).orElse(false), net.minecraft.core.BlockPos.ZERO, 6400, 32, 64
					);
					return found == null ? null : new int[]{found.getFirst().getX(), found.getFirst().getZ()};
				});
				if (place == null) {
					continue;
				}

				int x = place[0];
				int z = place[1];
				int ground = world.getServer().computeOnServer(server -> server.overworld()
					.getChunk(x >> 4, z >> 4)
					.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING, x & 15, z & 15) + 1);
				String at = x + " " + (ground + 14) + " " + z;
				world.getServer().runCommand("tp @a " + x + " 230 " + z);
				context.waitTicks(100);
				readmeShot(context, world, "time 1000", "tp @a " + at + " -60 -6", "r" + p + "_dawn_ground");
				readmeShot(context, world, "time 5000", "tp @a " + at + " -60 12", "r" + p + "_morning_ground");
				readmeShot(context, world, "time 6000", "tp @a " + x + " 228 " + z + " -60 2", "r" + p + "_day_level");
				readmeShot(context, world, "time 12000", "tp @a " + x + " 470 " + z + " 90 14", "r" + p + "_sunset_above");
				readmeShot(context, world, "time 12000", "tp @a " + at + " 90 -4", "r" + p + "_sunset_ground");
			}
		}
	}

	private static void precipShots(ClientGameTestContext context) {
		try (TestSingleplayerContext world = context.worldBuilder()
			.setUseConsistentSettings(false)
			.adjustSettings(s -> {
				s.setWorldType(s.getNormalPresetList().getFirst());
				s.setSeed("nimbus-precip");
				s.setAllowCommands(true);
			})
			.create()) {
			world.getConnection().waitForChunksRender();
			world.getServer().runCommand("gamerule advance_time false");
			world.getServer().runCommand("gamerule send_command_feedback false");
			world.getServer().runCommand("gamemode spectator @a");
			world.getServer().runCommand("weather clear");
			context.runOnClient(mc -> mc.options.renderDistance().set(12));
			setProfiling(context, true);
			int[] plains = findBiome(world, "plains");
			int[] river = findBiome(world, "river");
			int[] snowy = findBiome(world, "snowy_plains");

			// Fog in clear weather, before any rain: at noon (little), at midnight and at dawn.
			if (river != null) {
				String tp = groundTp(context, world, river[0] - 96, river[1], 6, " -90 4");
				fogShot(context, world, "time set 6000", tp, "p1_fog_noon_dry");
				fogShot(context, world, "time set 18000", tp, "p1_fog_midnight");
				fogShot(context, world, "time set 23500", tp, "p1_fog_dawn");
			}

			// Rain strengths: steady rain, a thunderstorm, and the same rain without rain levels.
			if (plains != null) {
				String tp = groundTp(context, world, plains[0], plains[1], 2, " -60 6");
				world.getServer().runCommand("weather rain");
				context.waitTicks(300);
				precipShot(context, world, "time set 6000", tp, "p2_rain");
				setFlag(context, "rainLevels", false);
				precipShot(context, world, "time set 6000", tp, "p2_rain_off");
				setFlag(context, "rainLevels", true);
				world.getServer().runCommand("weather thunder");
				context.waitTicks(300);
				precipShot(context, world, "time set 6000", tp, "p3_thunder");
				// Looking straight up into the rain: vanilla's columns all draw the same slice of the rain
				// texture and line its empty strips up into lanes without a drop.
				String up = groundTp(context, world, plains[0], plains[1], 2, " -60 -90");
				precipShot(context, world, "time set 6000", up, "p3_thunder_up");
				context.runOnClient(mc -> dev.nimbusclouds.client.weather.LocalWeather.alignedRainTexture = true);
				precipShot(context, world, "time set 6000", up, "p3_thunder_up_aligned");
				context.runOnClient(mc -> dev.nimbusclouds.client.weather.LocalWeather.alignedRainTexture = false);
			}

			// Snow in a cold biome: steady, then a blizzard; from afar, snow curtains under the showers.
			if (snowy != null) {
				String tp = groundTp(context, world, snowy[0], snowy[1], 2, " -60 6");
				world.getServer().runCommand("weather rain");
				context.waitTicks(200);
				precipShot(context, world, "time set 6000", tp, "p4_snow");
				world.getServer().runCommand("weather thunder");
				context.waitTicks(200);
				precipShot(context, world, "time set 6000", tp, "p4_blizzard");
			}

			// After the rain, the air stays damp: mist at noon, under a clearing sky.
			world.getServer().runCommand("weather clear");
			if (river != null) {
				String tp = groundTp(context, world, river[0] - 96, river[1], 6, " -90 4");
				fogShot(context, world, "time set 6000", tp, "p5_fog_noon_after_rain");
			}

			// The rain and snow seen from afar, under showers and storm cells.
			setConfig(context, "stormFrequency", 1.0);
			setConfig(context, "coverage", 0.4);
			context.waitTicks(200);
			if (plains != null) {
				precipShot(context, world, "time set 6000", groundTp(context, world, plains[0], plains[1], 30, " -60 -4"), "p6_curtains");
				precipShot(context, world, "time set 6000", groundTp(context, world, plains[0], plains[1], 30, " 30 -4"), "p6_curtains_b");
			}

			if (snowy != null) {
				precipShot(context, world, "time set 6000", groundTp(context, world, snowy[0], snowy[1], 30, " -60 -4"), "p7_snow_curtains");
				precipShot(context, world, "time set 6000", groundTp(context, world, snowy[0], snowy[1], 30, " 30 -4"), "p7_snow_curtains_b");
			}

			// A storm seen from outside, a few hundred blocks away, and from under it near its edge.
			String[][] places = {{"p8_rain", "plains"}, {"p9_snow", "snowy"}};
			for (String[] place : places) {
				int[] centre = place[1].equals("plains") ? plains : snowy;
				if (centre == null) {
					continue;
				}

				world.getServer().runCommand("tp @a " + centre[0] + " 200 " + centre[1]);
				context.waitTicks(200);
				int[] storm = findRainNear(context, centre[0], centre[1]);
				if (storm == null) {
					System.out.println("[nimbus-test] no storm near " + place[1]);
					continue;
				}

				System.out.println("[nimbus-test] storm near " + place[1] + " at " + storm[0] + "," + storm[1]);
				precipShot(context, world, "time set 6000", groundTp(context, world, storm[0] - 420, storm[1], 20, " -90 -2"), place[0] + "_storm_far");
				precipShot(context, world, "time set 6000", groundTp(context, world, storm[0] - 40, storm[1], 3, " -90 -12"), place[0] + "_under_edge");
				precipShot(context, world, "time set 6000", groundTp(context, world, storm[0], storm[1], 3, " 0 -35"), place[0] + "_under_up");
				setFlag(context, "distantRain", false);
				context.waitTicks(40);
				precipShot(context, world, "time set 6000", groundTp(context, world, storm[0] - 420, storm[1], 20, " -90 -2"), place[0] + "_storm_far_nocurtains");
				precipShot(context, world, "time set 6000", groundTp(context, world, storm[0], storm[1], 3, " 0 -35"), place[0] + "_under_up_nocurtains");
				setFlag(context, "distantRain", true);
			}

			setConfig(context, "stormFrequency", 0.35);
			setConfig(context, "coverage", 0.5);
			setProfiling(context, false);
		}
	}

	private static void mountainShots(ClientGameTestContext context) {
		try (TestSingleplayerContext world = context.worldBuilder()
			.setUseConsistentSettings(false)
			.adjustSettings(s -> {
				// Sprez's Realistic Terrain Generator when it is installed (-Pcompat=srtg), otherwise amplified.
				var presets = new java.util.ArrayList<>(s.getNormalPresetList());
				presets.addAll(s.getAltPresetList());
				var preset = presets.stream()
					.filter(p -> p.preset() != null && p.preset().unwrapKey().map(k -> k.identifier().getNamespace().equals("terraintool")).orElse(false))
					.findFirst()
					.or(() -> presets.stream().filter(p -> p.isAmplified()).findFirst())
					.orElse(s.getNormalPresetList().getFirst());
				System.out.println("[nimbus-test] world preset " + (preset.preset() == null ? "?" : preset.preset().unwrapKey().map(Object::toString).orElse("?")));
				s.setWorldType(preset);
				s.setSeed("nimbus-mountains");
				s.setAllowCommands(true);
			})
			.create()) {
			world.getConnection().waitForChunksRender();
			world.getServer().runCommand("gamerule advance_time false");
			world.getServer().runCommand("gamerule send_command_feedback false");
			world.getServer().runCommand("gamemode spectator @a");
			world.getServer().runCommand("weather clear");
			context.runOnClient(mc -> mc.options.renderDistance().set(16));
			setProfiling(context, true);

			// Let the ground map fill in (from Far View with SRTG, or the generator), then pick from it the
			// highest ground where it rains (dry land has hardly any clouds) and a slope 1 to 2 km from it,
			// about 250 blocks lower, to look from.
			setInt(context, "farDistance", 16384);
			// Clouds everywhere, even over the dry land where the tallest mountains often are.
			setConfig(context, "dryBiomes", 0.0);
			context.waitTicks(1200);
			int[] spot = world.getServer().computeOnServer(server -> {
				var level = server.overworld();
				Object grid;
				try {
					Class<?> map = Class.forName("dev.nimbusclouds.client.terrain.GroundMap");
					grid = map.getMethod("grid").invoke(map.getField("INSTANCE").get(null));
				} catch (ReflectiveOperationException e) {
					throw new RuntimeException(e);
				}

				var ground = (dev.nimbusclouds.client.terrain.GroundMap.Grid) grid;
				java.util.function.IntBinaryOperator height = (x, z) -> (int) ground.at(x, z);
				int bestX = 0, bestZ = 0, best = Integer.MIN_VALUE;
				for (int z = -15000; z <= 15000; z += 128) {
					for (int x = -15000; x <= 15000; x += 128) {
						int h = height.applyAsInt(x, z);
						if (h > best) {
							best = h;
							bestX = x;
							bestZ = z;
						}
					}
				}

				int lowX = bestX + 1500, lowZ = bestZ, low = Integer.MIN_VALUE;
				int target = best - 250;
				for (int a = 0; a < 48; a++) {
					for (int r = 1000; r <= 2000; r += 250) {
						int x = bestX + (int) Math.round(Math.cos(a * Math.PI / 24.0) * r);
						int z = bestZ + (int) Math.round(Math.sin(a * Math.PI / 24.0) * r);
						int h = height.applyAsInt(x, z);
						if (low == Integer.MIN_VALUE || Math.abs(h - target) < Math.abs(low - target)) {
							low = h;
							lowX = x;
							lowZ = z;
						}
					}
				}

				return new int[]{bestX, bestZ, best, lowX, lowZ, low};
			});
			System.out.println("[nimbus-test] peak " + spot[0] + "," + spot[1] + " y=" + spot[2] + "; valley " + spot[3] + "," + spot[4] + " y=" + spot[5]);
			// Looking from the valley towards the peak (Minecraft yaw: 0 is +z, 90 is -x).
			float yaw = (float) Math.toDegrees(Math.atan2(-(spot[0] - spot[3]), spot[1] - spot[4]));
			String valley = groundTp(context, world, spot[3], spot[4], 30, " " + yaw + " -8");
			String away = groundTp(context, world, spot[3], spot[4], 30, " " + (yaw + 180.0F) + " -4");
			String summit = groundTp(context, world, spot[0], spot[1], 40, " " + (yaw + 180.0F) + " 8");
			// From halfway up, across the range towards the far land.
			String side = groundTp(context, world, (spot[0] + spot[3]) / 2, (spot[1] + spot[4]) / 2, 30, " " + (yaw + 90.0F) + " -3");

			String[][] configs = {{"_user", "448"}, {"_default", "0"}};
			for (String[] config : configs) {
				setInt(context, "minHeight", Integer.parseInt(config[1]));
				setInt(context, "farDistance", 16384);
				// Each view now and as before the ground map, to compare.
				for (boolean before : new boolean[]{false, true}) {
					context.runOnClient(mc -> dev.nimbusclouds.client.terrain.GroundMap.disabledForTests = before);
					String tag = config[0] + (before ? "_before" : "");
					mountainShot(context, world, valley, "m1_valley" + tag);
					mountainShot(context, world, away, "m2_away" + tag);
					mountainShot(context, world, summit, "m3_summit" + tag);
					mountainShot(context, world, side, "m4_side" + tag);
				}

				context.runOnClient(mc -> dev.nimbusclouds.client.terrain.GroundMap.disabledForTests = false);
			}
		}
	}

	private static void userWorldShots(ClientGameTestContext context) {
		// The test run clears its saves folder on start, so copy the world (NIMBUS_USER_WORLD) only now.
		context.runOnClient(mc -> {
			java.nio.file.Path from = java.nio.file.Path.of(System.getenv("NIMBUS_USER_WORLD"));
			java.nio.file.Path to = mc.gameDirectory.toPath().resolve("saves").resolve("nimbus-user-world");
			try (var files = java.nio.file.Files.walk(from)) {
				for (java.nio.file.Path file : (Iterable<java.nio.file.Path>) files::iterator) {
					String rel = from.relativize(file).toString();
					if (rel.equals("session.lock") || rel.startsWith("voxy")) {
						continue;
					}

					java.nio.file.Path target = to.resolve(rel);
					if (java.nio.file.Files.isDirectory(file)) {
						java.nio.file.Files.createDirectories(target);
					} else {
						java.nio.file.Files.copy(file, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
					}
				}
			} catch (java.io.IOException e) {
				throw new java.io.UncheckedIOException(e);
			}
		});
		context.runOnClient(mc -> mc.createWorldOpenFlows().openWorld("nimbus-user-world", () -> System.out.println("[nimbus-test] opening the world was cancelled")));
		// A world with experimental settings asks first: go on without a backup (this is only a copy).
		context.waitFor(mc -> mc.level != null || mc.gui.screen() instanceof net.minecraft.client.gui.screens.BackupConfirmScreen, 20 * 60);
		if (context.computeOnClient(mc -> mc.gui.screen() instanceof net.minecraft.client.gui.screens.BackupConfirmScreen)) {
			context.clickScreenButton("selectWorld.backupJoinSkipButton");
		}

		context.waitFor(mc -> mc.level != null && mc.player != null && mc.gui.screen() == null, 20 * 120);
		context.waitTicks(200);
		String[] pos = System.getenv().getOrDefault("NIMBUS_USER_POS", "0 200 0 0 0").split(" ");
		java.util.function.Consumer<String> command = c -> context.runOnClient(mc -> {
			var server = mc.getSingleplayerServer();
			server.execute(() -> server.getCommands().performPrefixedCommand(server.createCommandSourceStack(), c));
		});
		command.accept("gamerule advance_time false");
		command.accept("gamerule send_command_feedback false");
		command.accept("weather clear");
		command.accept("time set 6000");
		command.accept("gamemode spectator @a");
		setProfiling(context, true);
		float yaw = Float.parseFloat(pos[3]);
		String[] looks = {"u1_view", "u2_right", "u3_back", "u4_left"};
		for (boolean before : new boolean[]{false, true}) {
			context.runOnClient(mc -> dev.nimbusclouds.client.terrain.GroundMap.disabledForTests = before);
			for (int k = 0; k < looks.length; k++) {
				command.accept("tp @a " + pos[0] + " " + pos[1] + " " + pos[2] + " " + (yaw + 90.0F * k) + " " + pos[4]);
				context.waitTicks(k == 0 ? 900 : 300);
				String name = looks[k] + (before ? "_before" : "");
				context.takeScreenshot(name);
				context.runOnClient(mc -> System.out.println("[NimbusTest] " + name + " cam=" + mc.player.position() + " " + rendererState()));
			}
		}

		context.runOnClient(mc -> dev.nimbusclouds.client.terrain.GroundMap.disabledForTests = false);
		context.runOnClient(mc -> mc.disconnectWithSavingScreen());
		context.waitFor(mc -> mc.level == null, 20 * 60);
	}

	private static void mountainShot(ClientGameTestContext context, TestSingleplayerContext world, String tp, String name) {
		world.getServer().runCommand("time set 6000");
		world.getServer().runCommand(tp);
		// Far View fills the far land in over a while after each move.
		context.waitTicks(400);
		context.takeScreenshot(name);
		context.runOnClient(mc -> System.out.println("[NimbusTest] " + name + " cam=" + mc.player.position() + " " + rendererState()));
	}

	private static int[] findBiome(TestSingleplayerContext world, String biome) {
		int[] at = world.getServer().computeOnServer(server -> {
			var found = server.overworld().findClosestBiome3d(
				b -> b.unwrapKey().map(k -> k.identifier().getPath().equals(biome)).orElse(false), net.minecraft.core.BlockPos.ZERO, 6400, 32, 64
			);
			return found == null ? null : new int[]{found.getFirst().getX(), found.getFirst().getZ()};
		});
		System.out.println("[nimbus-test] " + biome + (at == null ? " not found" : " at " + at[0] + "," + at[1]));
		return at;
	}

	/** A tp command to this column, {@code above} blocks over its ground (loads the place first). */
	private static String groundTp(ClientGameTestContext context, TestSingleplayerContext world, int x, int z, int above, String look) {
		world.getServer().runCommand("tp @a " + x + " 200 " + z);
		context.waitTicks(80);
		int ground = world.getServer().computeOnServer(server ->
			server.overworld().getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING, x, z));
		return "tp @a " + x + " " + (ground + above) + " " + z + look;
	}

	private static void weatherShots(ClientGameTestContext context) {
		try (TestSingleplayerContext world = context.worldBuilder()
			.setUseConsistentSettings(false)
			.adjustSettings(s -> {
				s.setWorldType(s.getNormalPresetList().getFirst());
				s.setSeed("nimbus-precip");
				s.setAllowCommands(true);
			})
			.create()) {
			world.getConnection().waitForChunksRender();
			world.getServer().runCommand("gamerule advance_time false");
			world.getServer().runCommand("gamerule send_command_feedback false");
			world.getServer().runCommand("gamemode spectator @a");
			world.getServer().runCommand("weather clear");
			world.getServer().runCommand("time set 6000");
			context.runOnClient(mc -> mc.options.renderDistance().set(12));
			setProfiling(context, true);
			setFlag(context, "smoothWeather", true);
			int[] plains = findBiome(world, "plains");
			int x = plains == null ? 0 : plains[0];
			int z = plains == null ? 0 : plains[1];
			String tp = groundTp(context, world, x, z, 2, " -60 -8");
			world.getServer().runCommand(tp);
			context.waitTicks(300);
			weatherShot(context, "w0_clear");
			if (!"lightning".equals(System.getenv("NIMBUS_FOCUS"))) {
				transitionShots(context, world, x, z, tp);
			}

			lightningShots(context, world);
			setProfiling(context, false);
		}
	}

	/** Overcast spells and the rain coming and going, with the gradual weather changes. */
	private static void transitionShots(ClientGameTestContext context, TestSingleplayerContext world, int x, int z, String tp) {
		// An overcast spell, and back.
		setConfig(context, "overcastDays", 1.0);
		context.waitTicks(1300);
		weatherShot(context, "w1_overcast");
		world.getServer().runCommand(groundTp(context, world, x, z, 2, " -60 -60"));
		context.waitTicks(60);
		weatherShot(context, "w1_overcast_up");
		world.getServer().runCommand(tp);
		setConfig(context, "overcastDays", 0.0);
		context.waitTicks(1300);
		weatherShot(context, "w2_clear_again");

		// The server starts the rain: the clouds come in first, then the rain.
		world.getServer().runCommand("weather rain");
		int[] in = {0, 200, 400, 600, 900, 1200, 1800};
		int at = 0;
		for (int t : in) {
			context.waitTicks(Math.max(1, t - at));
			at = t;
			weatherShot(context, String.format("w3_rain_%03ds", t / 20));
		}

		// ...and stops it: the rain goes first, the clouds break up after.
		world.getServer().runCommand("weather clear");
		int[] out = {0, 200, 400, 800, 1600, 2800};
		at = 0;
		for (int t : out) {
			context.waitTicks(Math.max(1, t - at));
			at = t;
			weatherShot(context, String.format("w4_clear_%03ds", t / 20));
		}
	}

	/** Lightning inside the clouds. */
	private static void lightningShots(ClientGameTestContext context, TestSingleplayerContext world) {
		// Lightning inside the clouds: a strong flash held still in front of the camera, by night and
		// by day in a thunderstorm (both should show), and by day in fair weather (it should not).
		setFlag(context, "smoothWeather", false);
		world.getServer().runCommand("weather thunder");
		context.waitTicks(200);
		flashShots(context, world, "time set 18000", "w5_night_thunder", 1.4F);
		flashShots(context, world, "time set 18000", "w5_night_thunder_weak", 0.5F);
		flashShots(context, world, "time set 6000", "w6_noon_thunder", 1.4F);
		world.getServer().runCommand("weather clear");
		setConfig(context, "stormFrequency", 1.0);
		context.waitTicks(300);
		flashShots(context, world, "time set 6000", "w7_noon_fair", 1.4F);
		flashShots(context, world, "time set 18000", "w8_night_fair", 1.4F);
		setConfig(context, "stormFrequency", 0.35);
	}

	/** The view without and with a strong flash 300 blocks ahead, in the clouds. */
	private static void flashShots(ClientGameTestContext context, TestSingleplayerContext world, String time, String name, float strength) {
		world.getServer().runCommand(time);
		context.waitTicks(100);
		weatherShot(context, name + "_dark");
		context.runOnClient(mc -> {
			var camera = mc.gameRenderer.mainCamera();
			double yaw = Math.toRadians(mc.player.getYRot());
			double x = camera.position().x - Math.sin(yaw) * 300.0;
			double z = camera.position().z + Math.cos(yaw) * 300.0;
			double y = dev.nimbusclouds.client.render.NimbusCloudRenderer.deckBottomY() + 30.0;
			dev.nimbusclouds.client.weather.Lightning.holdForTests = true;
			dev.nimbusclouds.client.weather.Lightning.clearForTests();
			dev.nimbusclouds.client.weather.Lightning.strike(mc, x, y, z, strength);
		});
		context.waitTicks(5);
		weatherShot(context, name + "_flash");
		context.runOnClient(mc -> {
			dev.nimbusclouds.client.weather.Lightning.clearForTests();
			dev.nimbusclouds.client.weather.Lightning.holdForTests = false;
		});
	}

	private static void weatherShot(ClientGameTestContext context, String name) {
		context.takeScreenshot(name);
		context.runOnClient(mc -> {
			String weather;
			try {
				weather = (String) Class.forName("dev.nimbusclouds.client.weather.WeatherTransition").getMethod("describe").invoke(null);
			} catch (ReflectiveOperationException e) {
				weather = "unavailable: " + e;
			}

			System.out.println("[NimbusTest] " + name + " " + weather + " vanillaRain=" + mc.level.getRainLevel(1.0F) + " " + rendererState());
		});
	}

	private static void precipShot(ClientGameTestContext context, TestSingleplayerContext world, String time, String tp, String name) {
		world.getServer().runCommand(time);
		world.getServer().runCommand(tp);
		context.waitTicks(140);
		context.takeScreenshot(name);
		context.runOnClient(mc -> {
			String weather;
			try {
				weather = (String) Class.forName("dev.nimbusclouds.client.weather.LocalWeather").getMethod("debugState").invoke(null);
			} catch (ReflectiveOperationException e) {
				weather = "unavailable: " + e;
			}

			System.out.println("[NimbusTest] " + name + " " + weather + " rainLevel=" + mc.level.getRainLevel(1.0F) + " thunder=" + mc.level.getThunderLevel(1.0F));
		});
	}

	private static void readmeShot(ClientGameTestContext context, TestSingleplayerContext world, String time, String tp, String name) {
		world.getServer().runCommand(time.replace("time ", "time set "));
		world.getServer().runCommand(tp);
		context.waitTicks(160);
		context.takeScreenshot(name);
	}

	private static void fogShots(ClientGameTestContext context) {
		try (TestSingleplayerContext world = context.worldBuilder()
			.setUseConsistentSettings(false)
			.adjustSettings(s -> {
				s.setWorldType(s.getNormalPresetList().getFirst());
				s.setSeed("nimbus-fog");
				s.setAllowCommands(true);
			})
			.create()) {
			world.getConnection().waitForChunksRender();
			world.getServer().runCommand("gamerule advance_time false");
			world.getServer().runCommand("gamemode spectator @a");
			world.getServer().runCommand("weather clear");
			context.runOnClient(mc -> mc.options.renderDistance().set(12));
			setProfiling(context, true);
			String[][] sites = {{"swamp", "swamp"}, {"river", "river"}, {"desert", "desert"}};
			for (int s = 0; s < sites.length; s++) {
				String biome = sites[s][1];
				int[] at = world.getServer().computeOnServer(server -> {
					net.minecraft.server.level.ServerLevel level = server.overworld();
					var found = level.findClosestBiome3d(
						b -> b.unwrapKey().map(k -> k.identifier().getPath().equals(biome)).orElse(false), net.minecraft.core.BlockPos.ZERO, 6400, 32, 64
					);
					return found == null ? null : new int[]{found.getFirst().getX(), found.getFirst().getZ()};
				});
				if (at == null) {
					System.out.println("[nimbus-test] no " + biome + " near spawn");
					continue;
				}

				String name = "g" + (s + 1) + "_" + sites[s][0];
				int x = at[0];
				int z = at[1];
				// Load the place first, then stand 96 blocks west of it, a little above the ground, looking east.
				world.getServer().runCommand("tp @a " + x + " 200 " + z);
				context.waitTicks(100);
				int ground = world.getServer().computeOnServer(server -> Math.max(
					server.overworld().getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING, x - 96, z),
					server.overworld().getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING, x, z)
				));
				System.out.printf("[nimbus-test] %s at %d,%d ground=%d%n", biome, x, z, ground);
				String low = "tp @a " + (x - 96) + " " + (ground + 6) + " " + z + " -90 4";
				String high = "tp @a " + (x - 160) + " " + (ground + 70) + " " + z + " -90 28";
				boolean desert = "desert".equals(biome);
				String[][] times = desert
					? new String[][] {{"time set 0", "dawn"}, {"time set 6000", "noon"}}
					: new String[][] {{"time set 0", "dawn"}, {"time set 2500", "morning"}, {"time set 6000", "noon"}, {"time set 18000", "night"}};
				for (String[] time : times) {
					fogShot(context, world, time[0], low, name + "_" + time[1]);
					if (!"morning".equals(time[1])) {
						setFlag(context, "volumetricFog", false);
						fogShot(context, world, time[0], low, name + "_" + time[1] + "_off");
						setFlag(context, "volumetricFog", true);
					}
				}

				fogShot(context, world, "time set 0", high, name + "_dawn_above");
				if (!desert) {
					setFlag(context, "volumetricFog", false);
					fogShot(context, world, "time set 0", high, name + "_dawn_above_off");
					setFlag(context, "volumetricFog", true);
				}
			}

			// A stone hut by the swamp with an open doorway: the fog drifts a little way in, never through the walls.
			int[] hut = world.getServer().computeOnServer(server -> {
				var found = server.overworld().findClosestBiome3d(
					b -> b.is(net.minecraft.world.level.biome.Biomes.SWAMP), net.minecraft.core.BlockPos.ZERO, 6400, 32, 64
				);
				return found == null ? null : new int[]{found.getFirst().getX(), found.getFirst().getZ()};
			});
			if (hut != null) {
				int hx = hut[0] - 70;
				int hz = hut[1];
				// Load the place first: the heightmap of an unloaded chunk says nothing.
				world.getServer().runCommand("tp @a " + hx + " 200 " + hz);
				context.waitTicks(100);
				int hy = world.getServer().computeOnServer(server ->
					server.overworld().getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, hx, hz));
				world.getServer().runCommand("fill " + hx + " " + hy + " " + (hz - 5) + " " + (hx + 10) + " " + (hy + 6) + " " + (hz + 5) + " stone hollow");
				world.getServer().runCommand("fill " + hx + " " + (hy + 1) + " " + (hz - 1) + " " + hx + " " + (hy + 3) + " " + (hz + 1) + " air");
				fogShot(context, world, "time set 0", "tp @a " + (hx - 18) + " " + (hy + 3) + " " + hz + " -90 8", "g5_hut_door");
				fogShot(context, world, "time set 0", "tp @a " + (hx + 8) + " " + (hy + 2) + " " + hz + " 90 0", "g5_hut_inside");
				setFlag(context, "volumetricFog", false);
				fogShot(context, world, "time set 0", "tp @a " + (hx + 8) + " " + (hy + 2) + " " + hz + " 90 0", "g5_hut_inside_off");
				setFlag(context, "volumetricFog", true);
			}

			// Rain thickens the fog, even at noon.
			world.getServer().runCommand("weather rain");
			context.waitTicks(200);
			int[] swamp = world.getServer().computeOnServer(server -> {
				var found = server.overworld().findClosestBiome3d(
					b -> b.is(net.minecraft.world.level.biome.Biomes.SWAMP), net.minecraft.core.BlockPos.ZERO, 6400, 32, 64
				);
				return found == null ? null : new int[]{found.getFirst().getX(), found.getFirst().getZ()};
			});
			if (swamp != null) {
				int ground = world.getServer().computeOnServer(server ->
					server.overworld().getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING, swamp[0] - 96, swamp[1]));
				fogShot(context, world, "time set 6000", "tp @a " + (swamp[0] - 96) + " " + (ground + 6) + " " + swamp[1] + " -90 4", "g4_swamp_noon_rain");
			}

			world.getServer().runCommand("weather clear");
			setProfiling(context, false);
		}
	}

	/** Like {@link #farShot}, at a given time, logging what the fog did and what it cost on the GPU. */
	private static void fogShot(ClientGameTestContext context, TestSingleplayerContext world, String time, String tp, String name) {
		world.getServer().runCommand(time);
		world.getServer().runCommand(tp);
		// Chunks, then the humidity map (1 s) and the fog map (3 s) catch up.
		context.waitTicks(160);
		context.takeScreenshot(name);
		context.runOnClient(mc -> System.out.println("[NimbusTest] " + name + " " + fogState() + " | " + rendererState()));
	}

	private static String fogState() {
		try {
			Class<?> c = Class.forName("dev.nimbusclouds.client.render.VolumetricFog");
			Object instance = c.getField("INSTANCE").get(null);
			return c.getMethod("debugState").invoke(instance) + " " + c.getMethod("timings").invoke(instance);
		} catch (ReflectiveOperationException e) {
			return "unavailable: " + e;
		}
	}

	/** Under a giant storm, then a hollow tower standing in the clouds, seen from outside and from inside. */
	private static void focusShots(ClientGameTestContext context, TestSingleplayerContext world) {
		// NIMBUS_FOCUS=horizon shows only the horizon.
		if ("horizon".equals(System.getenv("NIMBUS_FOCUS"))) {
			horizonShots(context, world);
			return;
		}

		// NIMBUS_FOCUS=perf measures frame times (no screenshots).
		if ("perf".equals(System.getenv("NIMBUS_FOCUS"))) {
			perfRuns(context, world);
			return;
		}

		// NIMBUS_FOCUS=shadows shows the clouds' shadows on the ground, with the setting on and off.
		// NIMBUS_FOCUS=void: past the last chunk, with the sky below the horizon (run with -Pcompat=sodium,voxy, which
		// takes the game's distance fog away): no cloud shadows may show where nothing was drawn.
		if ("void".equals(System.getenv("NIMBUS_FOCUS"))) {
			setConfig(context, "coverage", 0.5);
			context.waitTicks(200);
			shot(context, world, "time set 6000", "tp @a 0 120 0 -60 22", "v_shadows");
			shot(context, world, "time set 6000", "tp @a 0 120 0 -60 50", "v_shadows_down");
			setFlag(context, "cloudShadows", false);
			context.waitTicks(40);
			shot(context, world, "time set 6000", "tp @a 0 120 0 -60 22", "v_shadows_off");
			setFlag(context, "cloudShadows", true);
			return;
		}

		// NIMBUS_FOCUS=heights: fair-weather cumulus at low and middle coverage, from the ground, level with their base and from above.
		if ("heights".equals(System.getenv("NIMBUS_FOCUS"))) {
			setConfig(context, "stormFrequency", 0.0);
			for (double coverage : new double[]{0.2, 0.4}) {
				setConfig(context, "coverage", coverage);
				context.waitTicks(200);
				String c = String.valueOf(Math.round(coverage * 100));
				shot(context, world, "time set 6000", "tp @a 0 -50 0 -60 -8", "h" + c + "_ground");
				shot(context, world, "time set 6000", "tp @a 0 180 0 -60 -4", "h" + c + "_base");
				shot(context, world, "time set 6000", "tp @a 0 420 0 -60 22", "h" + c + "_above");
			}
			return;
		}

		if ("shadows".equals(System.getenv("NIMBUS_FOCUS"))) {
			shadowShots(context, world);
			return;
		}

		// NIMBUS_FOCUS=height compares cloud base heights seen from sea level.
		if ("height".equals(System.getenv("NIMBUS_FOCUS"))) {
			heightShots(context, world);
			return;
		}

		setConfig(context, "stormFrequency", 1.0);
		shot(context, world, "time set 6000", "tp @a 0 300 0 -60 20", "f0_storms");
		double[] giant = findGiant(context);
		if (giant != null) {
			int gx = (int) giant[0];
			int gz = (int) giant[1];
			System.out.printf("[nimbus-test] giant at %d,%d height=%.0f tower=%.0f anvil=%.0f%n", gx, gz, giant[2], giant[3], giant[4]);
			setConfig(context, "coverage", 0.3);
			int off = (int) (giant[3] * 1.6 + 300);
			shot(context, world, "time set 11500", "tp @a " + (gx - off) + " -40 " + gz + " -90 -22", "f1_giant_base_evening");
			shot(context, world, "time set 6000", "tp @a " + (gx - off) + " -40 " + gz + " -90 -22", "f2_giant_base_noon");
			shot(context, world, "time set 6000", "tp @a " + (gx - (int) (giant[3] * 0.6)) + " -40 " + gz + " -90 -45", "f3_giant_base_near");
			// Every species in turn, with all its features: side view, shelf cloud ahead, pouches under the anvil.
			String[] forms = {"calvus", "capillatus", "incus", "supercell"};
			// No low clouds (the giants do not depend on them): nothing hides the storms.
			setConfig(context, "coverage", 0.0);
			for (int form = 0; form < forms.length; form++) {
				setGiantForm(context, form);
				context.waitTicks(260);
				double[] g = findGiant(context);
				if (g == null) {
					System.out.println("[nimbus-test] no giant for form " + forms[form]);
					continue;
				}

				int x = (int) g[0];
				int z = (int) g[1];
				System.out.printf("[nimbus-test] %s at %d,%d height=%.0f tower=%.0f anvil=%.0f species=%.0f supercell=%.0f%n",
					forms[form], x, z, g[2], g[3], g[4], g[5], g[6]);
				String side = "tp @a " + x + " -40 " + (z - 2800) + " 0 -16";
				shot(context, world, "time set 6000", side, "f3s_" + form + "_" + forms[form] + "_side");
				shot(context, world, "time set 11500", side, "f3t_" + form + "_" + forms[form] + "_evening");
				// Ahead of the storm (it moves with the wind, about +x): the shelf cloud at its base.
				shot(context, world, "time set 6000", "tp @a " + (x + (int) (g[3] * 3.5)) + " -40 " + (z + (int) (g[3] * 1.2)) + " 109 -14", "f3u_" + form + "_" + forms[form] + "_front");
				if (form >= 2) {
					// Downwind, past the anvil, looking back up at its underside.
					double reach = g[4] * 1.7;
					shot(context, world, "time set 6000", "tp @a " + (x + (int) (reach * 0.94)) + " -40 " + (z + (int) (reach * 0.34)) + " 110 -32", "f3v_" + form + "_" + forms[form] + "_mammatus");
				}
			}

			setGiantForm(context, -1);
			setConfig(context, "coverage", 0.5);
		}

		// NIMBUS_FOCUS=giants stops after the giant storms.
		if ("giants".equals(System.getenv("NIMBUS_FOCUS"))) {
			return;
		}

		int[] storm = findRain(context);
		if (storm != null) {
			shot(context, world, "time set 6000", "tp @a " + (storm[0] - 700) + " -40 " + storm[1] + " -90 -14", "f4_storm_base");
		}

		setConfig(context, "stormFrequency", 0.35);
		horizonShots(context, world);
		setConfig(context, "coverage", 0.75);
		// A hollow tower (x 20..44, z -12..12) from the ground up through the clouds (base about y=192),
		// with a window band at y 196..206 on its west side.
		world.getServer().runCommand("forceload add -64 -64 128 64");
		fill(world, 20, -60, -12, 44, 240, 12, "stone");
		fill(world, 22, -59, -10, 42, 238, 10, "air");
		fill(world, 20, 196, -8, 21, 206, 8, "glass");
		context.runOnClient(mc -> mc.options.renderDistance().set(8));
		world.getServer().runCommand("tp @a 32 250 0");
		context.waitTicks(400);
		// Over several wind steps: the clouds drift past the tower and must never cross it.
		for (int i = 0; i < 3; i++) {
			farShot(context, world, "tp @a -30 150 -40 -57 -22", "f5_tower_below_" + i);
			farShot(context, world, "tp @a -20 420 -40 -57 55", "f6_tower_above_" + i);
			farShot(context, world, "tp @a 40 201 0 90 0", "f7_tower_inside_window_" + i);
			farShot(context, world, "tp @a 40 200 6 135 -10", "f8_tower_inside_corner_" + i);
		}

		// Shape changes next to the tower (growing voxels must stay out of it), then in the open sky.
		world.getServer().runCommand("tp @a -30 150 -40 -57 -22");
		for (int frame = 0; frame < 12; frame++) {
			context.waitTicks(20);
			context.takeScreenshot(String.format("f9_tower_morph_%02d", frame));
		}

		context.runOnClient(mc -> mc.options.renderDistance().set(5));
		morphBurst(context, world, "f10_morph");
	}

	private static void shot(ClientGameTestContext context, TestSingleplayerContext world, String time, String tp, String name) {
		world.getServer().runCommand(time);
		world.getServer().runCommand(tp);
		context.waitTicks(10);
		world.getConnection().waitForChunksRender();
		// Give the background mesher time to build the clouds around the new position.
		context.waitTicks(60);
		context.takeScreenshot(name);
		context.runOnClient(mc -> System.out.println("[NimbusTest] " + name + " cloudStatus=" + mc.options.cloudStatus().get()
			+ " range=" + mc.options.cloudRange().get() + " rd=" + mc.options.renderDistance().get() + " " + rendererState()));
	}

	private static void setProfiling(ClientGameTestContext context, boolean on) {
		context.runOnClient(mc -> {
			try {
				Class.forName("dev.nimbusclouds.client.render.NimbusCloudRenderer").getField("profiling").setBoolean(null, on);
			} catch (ReflectiveOperationException e) {
				throw new RuntimeException(e);
			}
		});
	}

	private static String timings() {
		try {
			Class<?> c = Class.forName("dev.nimbusclouds.client.render.NimbusCloudRenderer");
			return (String) c.getMethod("timings").invoke(c.getField("INSTANCE").get(null));
		} catch (ReflectiveOperationException e) {
			return "unavailable: " + e;
		}
	}

	private static String rendererState() {
		try {
			Class<?> c = Class.forName("dev.nimbusclouds.client.render.NimbusCloudRenderer");
			Object instance = c.getField("INSTANCE").get(null);
			return (String) c.getMethod("debugState").invoke(instance);
		} catch (ReflectiveOperationException e) {
			return "unavailable: " + e;
		}
	}

	/** Tower to the east (x 56..104), hill to the west (x -176..-32), both around z 0. */
	private static void terrainShots(ClientGameTestContext context, TestSingleplayerContext world, String suffix) {
		context.runOnClient(mc -> mc.options.renderDistance().set(12));
		farShot(context, world, "tp @a -20 430 190 180 45", "10_terrain_above" + suffix);
		farShot(context, world, "tp @a -60 150 200 160 6", "11_terrain_below" + suffix);
		farShot(context, world, "tp @a 230 170 30 80 4", "12_tower" + suffix);
		context.runOnClient(mc -> mc.options.renderDistance().set(5));
		topMap(context, "map" + suffix);
	}

	/** Top-down map of the cloud columns over the test terrain (x -300..212, z -256..256). */
	private static void topMap(ClientGameTestContext context, String name) {
		context.runOnClient(mc -> {
			try {
				Class<?> c = Class.forName("dev.nimbusclouds.client.render.NimbusCloudRenderer");
				Object instance = c.getField("INSTANCE").get(null);
				java.nio.file.Path dir = mc.gameDirectory.toPath().resolve("screenshots");
				java.nio.file.Files.createDirectories(dir);
				c.getMethod("writeTopMap", java.nio.file.Path.class, int.class, int.class, int.class)
					.invoke(instance, dir.resolve(name + ".png"), -300, -256, 512);
			} catch (ReflectiveOperationException | java.io.IOException e) {
				throw new RuntimeException(e);
			}
		});
	}

	/** Like {@link #shot} at noon, but with a fixed wait: far chunks can take longer than waitForChunksRender allows. */
	private static void farShot(ClientGameTestContext context, TestSingleplayerContext world, String tp, String name) {
		world.getServer().runCommand("time set 6000");
		world.getServer().runCommand(tp);
		context.waitTicks(200);
		context.takeScreenshot(name);
		context.runOnClient(mc -> System.out.println("[NimbusTest] " + name + " rd=" + mc.options.renderDistance().get() + " " + rendererState()));
	}

	/** The voxels over the 384 blocks around the origin next to their shadow, as the renderer sees them now. */
	private static void shadowMap(ClientGameTestContext context, String name) {
		context.runOnClient(mc -> {
			try {
				Class<?> c = Class.forName("dev.nimbusclouds.client.render.NimbusCloudRenderer");
				Object instance = c.getField("INSTANCE").get(null);
				java.nio.file.Path dir = mc.gameDirectory.toPath().resolve("screenshots");
				java.nio.file.Files.createDirectories(dir);
				c.getMethod("writeShadowMap", java.nio.file.Path.class, int.class, int.class, int.class)
					.invoke(instance, dir.resolve(name + ".png"), -192, -192, 384);
			} catch (ReflectiveOperationException | java.io.IOException e) {
				throw new RuntimeException(e);
			}
		});
	}

	/** Like {@link #farShot}, at any time of day. */
	private static void timedShot(ClientGameTestContext context, TestSingleplayerContext world, String time, String tp, String name) {
		world.getServer().runCommand(time);
		world.getServer().runCommand(tp);
		context.waitTicks(200);
		context.takeScreenshot(name);
		context.runOnClient(mc -> System.out.println("[NimbusTest] " + name + " rd=" + mc.options.renderDistance().get() + " " + rendererState()));
	}

	/** /fill in slabs small enough for the command's block limit. */
	private static void fill(TestSingleplayerContext world, int x1, int y1, int z1, int x2, int y2, int z2, String block) {
		int area = (x2 - x1 + 1) * (z2 - z1 + 1);
		int step = Math.max(1, 32_000 / area);
		for (int y = y1; y <= y2; y += step) {
			world.getServer().runCommand("fill " + x1 + " " + y + " " + z1 + " " + x2 + " " + Math.min(y2, y + step - 1) + " " + z2 + " " + block);
		}
	}

	private static void setFlag(ClientGameTestContext context, String field, boolean value) {
		context.runOnClient(mc -> {
			try {
				Class<?> c = Class.forName("dev.nimbusclouds.client.config.NimbusConfig");
				Object config = c.getMethod("get").invoke(null);
				c.getField(field).setBoolean(config, value);
				c.getMethod("save").invoke(null);
			} catch (ReflectiveOperationException e) {
				throw new RuntimeException(e);
			}
		});
	}

	/** A spot near the origin under a storm cell (asks the renderer), or null. */
	private static int[] findRain(ClientGameTestContext context) {
		return findRainNear(context, 0, 0);
	}

	/** A spot within 900 blocks of this one under a storm cell (asks the renderer), or null. */
	private static int[] findRainNear(ClientGameTestContext context, int cx, int cz) {
		return context.computeOnClient(mc -> {
			try {
				Class<?> c = Class.forName("dev.nimbusclouds.client.render.NimbusCloudRenderer");
				java.lang.reflect.Method rain = c.getMethod("cloudRainAt", double.class, double.class);
				int[] best = null;
				double bestDistance = Double.MAX_VALUE;
				for (int z = cz - 900; z <= cz + 900; z += 16) {
					for (int x = cx - 900; x <= cx + 900; x += 16) {
						if ((Float) rain.invoke(null, (double) x, (double) z) >= 0.7F) {
							// Prefer the middle of a cell: rain all around the four neighbours too.
							boolean inside = (Float) rain.invoke(null, x + 48.0, (double) z) >= 0.7F && (Float) rain.invoke(null, x - 48.0, (double) z) >= 0.7F
								&& (Float) rain.invoke(null, (double) x, z + 48.0) >= 0.7F && (Float) rain.invoke(null, (double) x, z - 48.0) >= 0.7F;
							double distance = Math.hypot(x - cx, z - cz);
							if (inside && distance < bestDistance) {
								bestDistance = distance;
								best = new int[]{x, z};
							}
						}
					}
				}

				return best;
			} catch (ReflectiveOperationException e) {
				throw new RuntimeException(e);
			}
		});
	}

	/** The far clouds slope down to the horizon: from the ground at noon and at sunset, and from above. */
	private static void horizonShots(ClientGameTestContext context, TestSingleplayerContext world) {
		setFlag(context, "giantStorms", false);
		context.runOnClient(mc -> mc.options.renderDistance().set(16));
		context.waitTicks(100);
		farShot(context, world, "tp @a 0 -50 0 -60 0", "f3h_horizon_ground");
		world.getServer().runCommand("time set 12000");
		world.getServer().runCommand("tp @a 0 -50 0 90 0");
		context.waitTicks(100);
		context.takeScreenshot("f3i_horizon_sunset");
		farShot(context, world, "tp @a 0 600 0 -60 0", "f3j_horizon_above");
		context.runOnClient(mc -> mc.options.renderDistance().set(5));
		setFlag(context, "giantStorms", true);
	}

	/**
	 * Average frame time with the clouds off and with growing reach, from the ground and from above the
	 * clouds. Each tick renders one frame, so wall time per tick is the frame time (plus a tick).
	 */
	private static void perfRuns(ClientGameTestContext context, TestSingleplayerContext world) {
		context.runOnClient(mc -> {
			mc.options.renderDistance().set(12);
			mc.options.cloudRange().set(64);
		});
		setInt(context, "heightOffset", 64);
		setInt(context, "maxDistance", 4096);
		setProfiling(context, true);
		world.getServer().runCommand("time set 6000");
		String[][] cameras = {{"ground", "tp @a 0 -50 0 -60 -5"}, {"above", "tp @a 0 420 0 -60 10"}};
		String only = System.getenv("NIMBUS_PERF");
		for (String[] camera : cameras) {
			world.getServer().runCommand(camera[1]);
			context.waitTicks(200);
			for (int far : new int[] {-1, 0, 4096, 16384}) {
				String label = far < 0 ? "off" : "far" + far;
				if (only != null && !only.contains(label)) continue;
				context.runOnClient(mc -> mc.options.cloudStatus().set(far < 0 ? net.minecraft.client.CloudStatus.OFF : net.minecraft.client.CloudStatus.FANCY));
				if (far >= 0) setInt(context, "farDistance", far);
				context.waitTicks(500);
				String name = camera[0] + "_" + label;
				context.runOnClient(mc -> System.out.println(String.format("[NimbusPerf] %-18s %s | %s", name, timings(), rendererState())));
			}
		}

		setProfiling(context, false);
		context.runOnClient(mc -> mc.options.cloudStatus().set(net.minecraft.client.CloudStatus.FANCY));
		setInt(context, "farDistance", 4096);
		setInt(context, "maxDistance", 1280);
		setInt(context, "heightOffset", 0);
	}

	/**
	 * Shadows of the clouds on the flat ground, with mobs and a small building in them: from the ground at
	 * noon, in the afternoon (long shadows to the east) and at night, straight down from below the clouds,
	 * and from above the clouds (the shadows lie beside the gaps, away from the sun). Each with the
	 * setting on and off, then the frame time with and without them.
	 */
	private static void shadowShots(ClientGameTestContext context, TestSingleplayerContext world) {
		setConfig(context, "coverage", 0.55);
		// With Voxy or Distant Horizons (-Pcompat=voxy or dh): the shadows on their distant terrain too.
		net.fabricmc.loader.api.FabricLoader loader = net.fabricmc.loader.api.FabricLoader.getInstance();
		if (loader.isModLoaded("voxy") || loader.isModLoaded("distanthorizons")) {
			lodShadowShots(context, world, loader.isModLoaded("voxy") ? "voxy" : "dh");
		}

		context.runOnClient(mc -> mc.options.renderDistance().set(12));
		// Something standing on the ground: a hut with a roof (its inside stays as it is) and a few cows.
		world.getServer().runCommand("forceload add -16 -16 112 112");
		fill(world, 30, -60, 12, 38, -55, 20, "stone_bricks");
		fill(world, 31, -60, 13, 37, -56, 19, "air");
		fill(world, 34, -60, 12, 34, -58, 12, "air");
		for (int i = 0; i < 6; i++) {
			world.getServer().runCommand("summon cow " + (14 + i * 4) + " -60 " + (4 + (i % 3) * 5) + " {NoAI:1b}");
		}

		// A lit beacon: its beam glows, so it must look the same in and out of the shadows.
		fill(world, 21, -61, 25, 23, -61, 27, "iron_block");
		fill(world, 22, -60, 26, 22, -60, 26, "beacon");
		// Block light: around torches and glowing blocks the shadow fades away, as the game's light map adds it.
		fill(world, 12, -60, 20, 12, -60, 20, "glowstone");
		fill(world, 16, -60, 16, 16, -60, 16, "torch");
		fill(world, 8, -60, 24, 8, -60, 24, "torch");

		String ground = "tp @a 0 -52 0 -60 22";
		String[][] scenes = {
			{"time set 6000", ground, "s1_noon_ground"},
			{"time set 9500", ground, "s2_afternoon_ground"},
			{"time set 6000", "tp @a 0 70 0 0 90", "s3_noon_straight_down"},
			{"time set 9500", "tp @a 0 70 0 0 90", "s4_afternoon_straight_down"},
			{"time set 9500", "tp @a 0 420 0 -60 55", "s5_afternoon_above_clouds"},
			{"time set 18000", ground, "s6_night_ground"},
			{"time set 4000", "tp @a 30 -52 30 180 20", "s7_morning_hut"},
			// Up among the clouds: what is translucent (fading clouds, rain curtains) must not take the ground's shadow.
			{"time set 6000", "tp @a 0 215 0 -60 -6", "s9_noon_among_clouds"},
		};
		for (String[] scene : scenes) {
			timedShot(context, world, scene[0], scene[1], scene[2]);
			if (scene[2].contains("straight_down")) {
				shadowMap(context, scene[2] + "_map");
			}

			// Long enough for the sky light to settle where it was without the shadows (it eases over a second).
			setFlag(context, "cloudShadows", false);
			context.waitTicks(40);
			context.takeScreenshot(scene[2] + "_off");
			setFlag(context, "cloudShadows", true);
		}

		// Improved transparency draws the shadows before the translucent world instead of after it.
		setImprovedTransparency(context, true);
		timedShot(context, world, "time set 6000", ground, "s8_noon_ground_oit");
		setImprovedTransparency(context, false);

		// GPU time of the pass (each tick of the test renders one frame), and the clouds' own for scale.
		world.getServer().runCommand("time set 6000");
		world.getServer().runCommand(ground);
		setProfiling(context, true);
		context.waitTicks(300);
		context.runOnClient(mc -> System.out.println("[NimbusPerf] shadows on " + timings() + " | " + rendererState()));
		setProfiling(context, false);
		setFlag(context, "cloudShadows", true);
		setConfig(context, "coverage", 0.5);
		context.runOnClient(mc -> mc.options.renderDistance().set(5));
	}

	/**
	 * The shadows on Voxy's or Distant Horizons' terrain: the game's own terrain only reaches 96 blocks,
	 * everything farther is theirs. Their terrain is loaded first with a long render distance.
	 */
	private static void lodShadowShots(ClientGameTestContext context, TestSingleplayerContext world, String mod) {
		context.runOnClient(mc -> mc.options.renderDistance().set(20));
		world.getServer().runCommand("tp @a 0 60 0 -60 25");
		context.waitTicks(mod.equals("dh") ? 900 : 500);
		context.runOnClient(mc -> mc.options.renderDistance().set(6));
		String[][] scenes = {
			{"time set 9500", "tp @a 0 60 0 -60 25", "l1_" + mod + "_afternoon_down"},
			{"time set 6000", "tp @a 0 -20 0 -60 8", "l2_" + mod + "_noon_low"},
		};
		for (String[] scene : scenes) {
			timedShot(context, world, scene[0], scene[1], scene[2]);
			setFlag(context, "cloudShadows", false);
			context.waitTicks(40);
			context.takeScreenshot(scene[2] + "_off");
			setFlag(context, "cloudShadows", true);
		}

		setProfiling(context, true);
		context.waitTicks(300);
		context.runOnClient(mc -> System.out.println("[NimbusPerf] " + mod + " shadows on " + timings() + " | " + rendererState()));
		setProfiling(context, false);
	}

	/** The clouds from sea level with the base at several minimum heights (0 = vanilla height). */
	private static void heightShots(ClientGameTestContext context, TestSingleplayerContext world) {
		setFlag(context, "giantStorms", false);
		// Vanilla height, the default (+64), and two higher floors.
		for (int min : new int[] {0, 256, 288, 320}) {
			setInt(context, "minHeight", min);
			farShot(context, world, "tp @a 0 64 0 -60 -20", "f3m_height_" + min);
		}

		setInt(context, "minHeight", 0);
		setFlag(context, "giantStorms", true);
	}

	/** Forces every giant storm to one form (0 calvus .. 3 supercell, all features on), or -1 for chance. */
	private static void setGiantForm(ClientGameTestContext context, int form) {
		context.runOnClient(mc -> {
			try {
				Class.forName("dev.nimbusclouds.client.cloud.CloudField").getField("debugForm").setInt(null, form);
			} catch (ReflectiveOperationException e) {
				throw new RuntimeException(e);
			}
		});
	}

	/** The nearest grown giant cumulonimbus as {x, z, height, tower radius, anvil radius}, or null. */
	private static double[] findGiant(ClientGameTestContext context) {
		return context.computeOnClient(mc -> {
			try {
				Class<?> c = Class.forName("dev.nimbusclouds.client.render.NimbusCloudRenderer");
				return (double[]) c.getMethod("nearestGiant", double.class, double.class).invoke(null, 0.0, 0.0);
			} catch (ReflectiveOperationException e) {
				throw new RuntimeException(e);
			}
		});
	}

	/** Frames from 0.4 s before a shape step (every 200 ticks) to 1.6 s after it. */
	private static void morphBurst(ClientGameTestContext context, TestSingleplayerContext world, String name) {
		world.getServer().runCommand("time set 6000");
		world.getServer().runCommand("tp @a 0 330 0 -60 12");
		context.waitTicks(60);
		long now = context.computeOnClient(mc -> mc.level.getGameTime());
		context.waitTicks((int) Math.floorMod(192 - now, 200L) + 200);
		for (int frame = 0; frame < 20; frame++) {
			long tick = context.computeOnClient(mc -> mc.level.getGameTime());
			context.takeScreenshot(String.format("%s_%02d_t%d", name, frame, Math.floorMod(tick, 200L)));
			context.waitTicks(2);
		}
	}

	private static void setImprovedTransparency(ClientGameTestContext context, boolean value) {
		context.runOnClient(mc -> mc.options.improvedTransparency().set(value));
	}

	private static void setMorph(ClientGameTestContext context, boolean value) {
		context.runOnClient(mc -> {
			try {
				Class.forName("dev.nimbusclouds.client.render.NimbusCloudRenderer").getField("shapeMorph").setBoolean(null, value);
			} catch (ReflectiveOperationException e) {
				throw new RuntimeException(e);
			}
		});
	}

	private static void setInt(ClientGameTestContext context, String field, int value) {
		context.runOnClient(mc -> {
			try {
				Class<?> c = Class.forName("dev.nimbusclouds.client.config.NimbusConfig");
				Object config = c.getMethod("get").invoke(null);
				c.getField(field).setInt(config, value);
				c.getMethod("save").invoke(null);
			} catch (ReflectiveOperationException e) {
				throw new RuntimeException(e);
			}
		});
	}

	private static void setConfig(ClientGameTestContext context, String field, double value) {
		context.runOnClient(mc -> {
			try {
				Class<?> c = Class.forName("dev.nimbusclouds.client.config.NimbusConfig");
				Object config = c.getMethod("get").invoke(null);
				c.getField(field).setDouble(config, value);
				c.getMethod("save").invoke(null);
			} catch (ReflectiveOperationException e) {
				throw new RuntimeException(e);
			}
		});
	}

	private static Screen configScreen() {
		try {
			return (Screen) Class.forName("dev.nimbusclouds.client.config.NimbusConfigScreen").getConstructor(Screen.class).newInstance((Object) null);
		} catch (ReflectiveOperationException e) {
			throw new RuntimeException(e);
		}
	}
}
