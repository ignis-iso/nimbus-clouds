package dev.nimbusclouds.test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;

/**
 * NIMBUS_FOCUS=iris: the clouds under Iris shader packs. Run with {@code -Pcompat=iris}. The packs are
 * third-party and never part of the repository: they are copied from {@code NIMBUS_SHADERPACK_DIR}
 * into the test's own game folder. {@code NIMBUS_PACKS} picks them (comma-separated zip names).
 *
 * <p>Each pack runs with its own clouds switched off in its options (how Nimbus is meant to be used
 * with it). Noon, sunset, night, rain and above the clouds, the ground under the clouds (the shadows), a
 * foggy morning in a valley, then the same sky from a turned and a moved camera (the clouds must stay
 * put in the world, not follow the view) and the held item in front of them. Last, the pack's sky
 * with Nimbus off, the reference for how the clouds should blend in.
 */
final class IrisShots {
	/** Options that switch a pack's own clouds off, by the start of the pack's file name. */
	private static final String[][] CLOUDS_OFF = {
		{"Complementary", "CLOUD_STYLE_DEFINE=0"},
		{"Solas", "VOLUMETRIC_CLOUDS=false\nPLANAR_CLOUDS=false\nVC_SHADOWS=false"},
		{"BSL", "CLOUDS=0"},
		{"Bliss", "VOLUMETRIC_CLOUDS=false"},
		{"photon", "CLOUDS_CUMULUS=false\nCLOUDS_ALTOCUMULUS=false\nCLOUDS_CIRRUS=false"},
	};

	private IrisShots() {
	}

	static void run(ClientGameTestContext context) {
		String dir = System.getenv("NIMBUS_SHADERPACK_DIR");
		String names = System.getenv().getOrDefault(
			"NIMBUS_PACKS", "ComplementaryReimagined_r5.9.3.zip,ComplementaryUnbound_r5.9.3.zip,Solas Shader V3.9.zip"
		);
		if (dir == null) {
			throw new IllegalStateException("NIMBUS_FOCUS=iris needs NIMBUS_SHADERPACK_DIR (a folder with the shader pack zips)");
		}

		List<String> packs = new ArrayList<>();
		context.runOnClient(mc -> {
			Path target = mc.gameDirectory.toPath().resolve("shaderpacks");
			try {
				Files.createDirectories(target);
				for (String name : names.split(",")) {
					Path source = Path.of(dir, name.trim());
					if (Files.isRegularFile(source)) {
						Files.copy(source, target.resolve(source.getFileName()), StandardCopyOption.REPLACE_EXISTING);
						packs.add(source.getFileName().toString());
					} else {
						System.out.println("[NimbusIris] missing pack " + source);
					}
				}
			} catch (IOException e) {
				throw new RuntimeException(e);
			}
		});

		// The vanilla fog back on (the main test switches it off): the packs draw their own anyway.
		context.runOnClient(mc -> {
			if (!net.minecraft.client.renderer.fog.FogRenderer.toggleFog()) {
				net.minecraft.client.renderer.fog.FogRenderer.toggleFog();
			}
		});

		try (TestSingleplayerContext world = context.worldBuilder()
			.setUseConsistentSettings(false)
			.adjustSettings(s -> {
				s.setWorldType(s.getNormalPresetList().getFirst());
				s.setSeed("nimbus-iris");
				s.setAllowCommands(true);
			})
			.create()) {
			world.getConnection().waitForChunksRender();
			world.getServer().runCommand("gamerule advance_time false");
			world.getServer().runCommand("gamerule send_command_feedback false");
			world.getServer().runCommand("gamemode spectator @a");
			world.getServer().runCommand("weather clear");
			context.runOnClient(mc -> mc.options.renderDistance().set(10));
			int[] place = findPlains(world);
			int x = place[0];
			int z = place[1];
			int ground = world.getServer().computeOnServer(server -> server.overworld()
				.getChunk(x >> 4, z >> 4)
				.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING, x & 15, z & 15) + 1);
			world.getServer().runCommand("tp @a " + x + " " + (ground + 30) + " " + z);
			// Sodium draws the chunks: the test API cannot tell when they are done, so give them time
			// (and Distant Horizons or Voxy their distant terrain past the render distance).
			boolean lods = net.fabricmc.loader.api.FabricLoader.getInstance().isModLoaded("distanthorizons")
				|| net.fabricmc.loader.api.FabricLoader.getInstance().isModLoaded("voxy");
			context.waitTicks(lods ? 1800 : 300);

			// Without a pack first: the reference look.
			scenes(context, world, x, z, ground, "vanilla");
			for (String pack : packs) {
				String label = pack.replaceAll("[^A-Za-z0-9]+", "_").replaceAll("_zip$", "");
				usePack(context, pack, cloudsOff(pack));
				scenes(context, world, x, z, ground, label);
				// The pack's sky alone, Nimbus switched off.
				setFlag(context, "enabled", false);
				shot(context, world, "time set 6000", "weather clear", "tp @a " + x + " " + (ground + 2) + " " + z + " -60 -22", label + "_sky_only_noon");
				setFlag(context, "enabled", true);
			}

			usePack(context, null, "");
		}
	}

	private static void scenes(ClientGameTestContext context, TestSingleplayerContext world, int x, int z, int ground, String label) {
		// NIMBUS_IRIS_SCENES=diag: only the look over the distant terrain from high up, each part of Nimbus
		// switched off in turn (to tell which draws what), and the sky overhead around the sun.
		if ("diag".equals(System.getenv("NIMBUS_IRIS_SCENES"))) {
			String high = "tp @a " + x + " " + (ground + 110) + " " + z + " -60 28";
			String up = "tp @a " + x + " " + (ground + 2) + " " + z + " 0 -55";
			// Rain over the distant terrain, from high up, with and without the distant rain.
			shot(context, world, "time set 6000", "weather rain", high, label + "_high_rain");
			setFlag(context, "distantRain", false);
			shot(context, world, "time set 6000", "weather rain", high, label + "_high_rain_no_distantRain");
			setFlag(context, "distantRain", true);
			world.getServer().runCommand("weather clear");
			// The setting sun behind the clouds.
			String west = "tp @a " + x + " " + (ground + 2) + " " + z + " 90 -12";
			shot(context, world, "time set 12300", "weather clear", west, label + "_sunset_sun");
			setFlag(context, "enabled", false);
			shot(context, world, "time set 12300", "weather clear", west, label + "_sunset_sun_off");
			setFlag(context, "enabled", true);
			// Noon, the sun high in the south (looking up through the clouds towards it).
			shot(context, world, "time set 5000", "weather clear", up, label + "_up");
			setFlag(context, "enabled", false);
			shot(context, world, "time set 5000", "weather clear", up, label + "_up_off");
			setFlag(context, "enabled", true);
			return;
		}

		String eye = x + " " + (ground + 2) + " " + z;
		shot(context, world, "time set 6000", "weather clear", "tp @a " + eye + " -60 -22", label + "_noon");
		shot(context, world, "time set 12000", "weather clear", "tp @a " + eye + " 90 -8", label + "_sunset");
		shot(context, world, "time set 23300", "weather clear", "tp @a " + eye + " -90 -8", label + "_sunrise");
		shot(context, world, "time set 18000", "weather clear", "tp @a " + eye + " -60 -22", label + "_night");
		shot(context, world, "time set 6000", "weather rain", "tp @a " + eye + " -60 -12", label + "_rain");
		shot(context, world, "time set 6000", "weather clear", "tp @a " + x + " 470 " + z + " -60 18", label + "_above");
		// Level with the horizon, a little above the ground: the distant clouds sink behind the distant
		// terrain (Distant Horizons' or Voxy's, past the render distance), never in front of it.
		String horizon = "tp @a " + x + " " + (ground + 25) + " " + z + " -60 2";
		shot(context, world, "time set 6000", "weather clear", horizon, label + "_horizon");
		setFlag(context, "enabled", false);
		shot(context, world, "time set 6000", "weather clear", horizon, label + "_horizon_off");
		setFlag(context, "enabled", true);
		// The ground under the clouds (their shadows) and a valley at dawn (the volumetric fog).
		shot(context, world, "time set 5000", "weather clear", "tp @a " + x + " " + (ground + 40) + " " + z + " -60 30", label + "_shadows");
		// The very next frames: nothing may flicker from one frame to the next (compare the three shots).
		context.waitTick();
		context.takeScreenshot("iris_" + label + "_shadows_next1");
		context.waitTick();
		context.takeScreenshot("iris_" + label + "_shadows_next2");
		shot(context, world, "time set 23500", "weather clear", "tp @a " + x + " " + (ground + 12) + " " + z + " -60 8", label + "_fog_dawn");
		// The noon sky again from a turned camera, then from 300 blocks away: the clouds keep their place.
		shot(context, world, "time set 6000", "weather clear", "tp @a " + eye + " 20 -35", label + "_turned");
		shot(context, world, "time set 6000", "weather clear", "tp @a " + (x + 300) + " " + (ground + 60) + " " + (z - 200) + " -150 -15", label + "_moved");
		// Standing on the ground with a block in hand: the hand stays in front of the clouds.
		world.getServer().runCommand("gamemode creative @a");
		world.getServer().runCommand("item replace entity @a weapon.mainhand with minecraft:grass_block");
		shot(context, world, "time set 6000", "weather clear", "tp @a " + x + " " + ground + " " + z + " -60 -30", label + "_hand");
		world.getServer().runCommand("item replace entity @a weapon.mainhand with minecraft:air");
		world.getServer().runCommand("gamemode spectator @a");
		world.getServer().runCommand("weather clear");
	}

	private static String cloudsOff(String pack) {
		for (String[] entry : CLOUDS_OFF) {
			if (pack.startsWith(entry[0])) {
				return entry[1];
			}
		}

		return "";
	}

	/** Switches to a pack (null: none) with these option lines in its settings file, then reloads Iris. */
	private static void usePack(ClientGameTestContext context, String pack, String options) {
		context.runOnClient(mc -> {
			try {
				if (pack != null) {
					Files.writeString(mc.gameDirectory.toPath().resolve("shaderpacks").resolve(pack + ".txt"), options + "\n");
				}

				Class<?> iris = Class.forName("net.irisshaders.iris.Iris");
				Object config = iris.getMethod("getIrisConfig").invoke(null);
				if (pack != null) {
					config.getClass().getMethod("setShaderPackName", String.class).invoke(config, pack);
				}

				config.getClass().getMethod("setShadersEnabled", boolean.class).invoke(config, pack != null);
				config.getClass().getMethod("save").invoke(config);
				iris.getMethod("reload").invoke(null);
				System.out.println("[NimbusIris] pack=" + pack + " options=" + options.replace('\n', ' ') + " inUse=" + packInUse());
			} catch (ReflectiveOperationException | IOException e) {
				throw new RuntimeException(e);
			}
		});
		context.waitTicks(40);
	}

	private static boolean packInUse() {
		try {
			Class<?> api = Class.forName("net.irisshaders.iris.api.v0.IrisApi");
			Object instance = api.getMethod("getInstance").invoke(null);
			return (boolean) api.getMethod("isShaderPackInUse").invoke(instance);
		} catch (ReflectiveOperationException e) {
			return false;
		}
	}

	private static void shot(ClientGameTestContext context, TestSingleplayerContext world, String time, String weather, String tp, String name) {
		world.getServer().runCommand(time);
		world.getServer().runCommand(weather);
		world.getServer().runCommand(tp);
		context.waitTicks(weather.contains("rain") ? 200 : 120);
		context.takeScreenshot("iris_" + name);
		context.runOnClient(mc -> System.out.println("[NimbusIris] " + name + " pack=" + packInUse() + " clouds=" + mc.options.cloudStatus().get() + " " + state()));
	}

	private static String state() {
		try {
			Class<?> c = Class.forName("dev.nimbusclouds.client.render.NimbusCloudRenderer");
			Object instance = c.getField("INSTANCE").get(null);
			String debug = (String) c.getMethod("debugState").invoke(instance);
			return debug.length() > 400 ? debug.substring(0, 400) : debug;
		} catch (ReflectiveOperationException e) {
			return "unavailable: " + e;
		}
	}

	private static int[] findPlains(TestSingleplayerContext world) {
		int[] found = world.getServer().computeOnServer(server -> {
			var pos = server.overworld().findClosestBiome3d(
				b -> b.unwrapKey().map(k -> k.identifier().getPath().equals("plains")).orElse(false), net.minecraft.core.BlockPos.ZERO, 3200, 32, 64
			);
			return pos == null ? null : new int[]{pos.getFirst().getX(), pos.getFirst().getZ()};
		});
		return found == null ? new int[]{0, 0} : found;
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
}
