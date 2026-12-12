package dev.nimbusclouds.client.debug;

import com.mojang.logging.LogUtils;
import dev.nimbusclouds.client.config.NimbusConfig;
import dev.nimbusclouds.client.render.NimbusCloudRenderer;
import dev.nimbusclouds.client.render.VolumetricFog;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.server.MinecraftServer;
import org.slf4j.Logger;

/**
 * Developer aid, inert for players: when {@code config/nimbusclouds-profile.txt} exists, its lines run
 * one after another once a world is loaded, to measure what each feature costs in a real game, with
 * every other mod in place. Settings changed by the script are never saved and are put back at the end.
 * Results go to the log ({@code [NimbusProfile]}) and to {@code nimbusclouds-profile.log} next to it.
 *
 * <pre>
 * wait 30                 seconds
 * cmd time set 23300      a command, on the integrated server (single player only)
 * set farDistance 0       a field of {@link NimbusConfig}, until "reset"
 * clouds off              the game's cloud setting (off, fast, fancy)
 * reset                   every field changed so far back to its value
 * measure all 20          average FPS over that many seconds, with the GPU timings of the clouds and the fog
 * quit                    closes the game
 * </pre>
 */
public final class ProfileScript {
	private static final Logger LOGGER = LogUtils.getLogger();
	private static final Path SCRIPT = FabricLoader.getInstance().getConfigDir().resolve("nimbusclouds-profile.txt");
	private static final Path OUT = FabricLoader.getInstance().getGameDir().resolve("nimbusclouds-profile.log");

	private static Deque<String> lines;
	private static final Map<String, Object> saved = new HashMap<>();
	private static long waitUntil;
	private static String measuring;
	private static long measureEnd;
	private static long measureNext;
	private static double fpsSum;
	private static int fpsMin;
	private static int fpsSamples;

	private ProfileScript() {
	}

	public static void tick(Minecraft minecraft) {
		if (lines == null) {
			if (minecraft.level == null || minecraft.player == null || !Files.isRegularFile(SCRIPT)) {
				return;
			}

			try {
				List<String> all = Files.readAllLines(SCRIPT);
				// Nobody touches the game while it measures: keep it from dropping to 30 FPS as if idle.
				minecraft.options.inactivityFpsLimit().set(net.minecraft.client.InactivityFpsLimit.MINIMIZED);
				lines = new ArrayDeque<>(all);
				write("---- " + java.time.LocalDateTime.now() + " ----");
			} catch (IOException e) {
				LOGGER.warn("Nimbus profile script unreadable", e);
				lines = new ArrayDeque<>();
			}
		}

		long now = System.nanoTime();
		if (measuring != null) {
			if (now >= measureNext) {
				int fps = minecraft.getFps();
				fpsSum += fps;
				fpsMin = Math.min(fpsMin, fps);
				fpsSamples++;
				measureNext = now + 1_000_000_000L;
			}

			if (now < measureEnd) {
				return;
			}

			double fps = fpsSum / Math.max(1, fpsSamples);
			write(String.format(Locale.ROOT, "%-14s fps=%6.1f (%.2f ms) min=%d | %s | %s | %s", measuring, fps, 1000.0 / fps, fpsMin,
				NimbusCloudRenderer.INSTANCE.timings(), VolumetricFog.INSTANCE.timings(), NimbusCloudRenderer.INSTANCE.debugState()));
			measuring = null;
			NimbusCloudRenderer.profiling = false;
		}

		if (now < waitUntil) {
			return;
		}

		while (!lines.isEmpty()) {
			String line = lines.poll().trim();
			if (line.isEmpty() || line.startsWith("#")) {
				continue;
			}

			String[] p = line.split("\\s+", 2);
			String arg = p.length > 1 ? p[1] : "";
			try {
				switch (p[0]) {
					case "wait" -> {
						waitUntil = now + (long) (Double.parseDouble(arg) * 1e9);
						return;
					}
					case "cmd" -> {
						MinecraftServer server = minecraft.getSingleplayerServer();
						if (server != null) {
							server.execute(() -> server.getCommands().performPrefixedCommand(server.createCommandSourceStack(), arg));
						}
					}
					case "set" -> set(arg);
					case "clouds" -> minecraft.options.cloudStatus().set(net.minecraft.client.CloudStatus.valueOf(arg.toUpperCase(Locale.ROOT)));
					case "reset" -> reset();
					case "measure" -> {
						String[] m = arg.split("\\s+");
						measuring = m[0];
						NimbusCloudRenderer.profiling = true;
						// Let the GPU timers settle on the new state for a second first.
						measureNext = now + 1_500_000_000L;
						measureEnd = measureNext + (long) (Double.parseDouble(m.length > 1 ? m[1] : "15") * 1e9);
						fpsSum = 0.0;
						fpsSamples = 0;
						fpsMin = Integer.MAX_VALUE;
						return;
					}
					case "quit" -> {
						reset();
						write("done");
						minecraft.stop();
						return;
					}
					default -> write("unknown line: " + line);
				}
			} catch (ReflectiveOperationException | RuntimeException e) {
				write("failed: " + line + " " + e);
			}
		}
	}

	private static void set(String arg) throws ReflectiveOperationException {
		String[] p = arg.split("\\s+");
		Field field = NimbusConfig.class.getField(p[0]);
		NimbusConfig config = NimbusConfig.get();
		saved.putIfAbsent(p[0], field.get(config));
		Class<?> type = field.getType();
		if (type == boolean.class) {
			field.setBoolean(config, Boolean.parseBoolean(p[1]));
		} else if (type == int.class) {
			field.setInt(config, Integer.parseInt(p[1]));
		} else {
			field.setDouble(config, Double.parseDouble(p[1]));
		}

		NimbusConfig.applyUnsaved();
	}

	private static void reset() throws ReflectiveOperationException {
		NimbusConfig config = NimbusConfig.get();
		for (Map.Entry<String, Object> e : saved.entrySet()) {
			NimbusConfig.class.getField(e.getKey()).set(config, e.getValue());
		}

		saved.clear();
		NimbusConfig.applyUnsaved();
	}

	private static void write(String line) {
		LOGGER.info("[NimbusProfile] {}", line);
		try {
			Files.writeString(OUT, line + System.lineSeparator(), StandardOpenOption.CREATE, StandardOpenOption.APPEND);
		} catch (IOException e) {
			LOGGER.warn("Nimbus profile log unwritable", e);
		}
	}
}
