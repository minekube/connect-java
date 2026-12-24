package com.minekube.connect.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;

import com.mojang.authlib.GameProfile;
import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.logging.Logger;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Pins the post-1.20.4 fake login handoff against the shape of Paper 26.4's
 * {@code ServerLoginPacketListenerImpl}.
 *
 * <p>Minecraft 26.4 (Paper 26.4+) renamed the offline verification entry point to
 * {@code startOfflineClientVerification(GameProfile)}; the 1.20.4-26.3 name
 * {@code startClientVerification(GameProfile)} no longer exists there, so connector 0.16.0 could
 * not initialize {@link ClassNames} at all on Paper 26.4.1 ({@code NoClassDefFoundError: Could not
 * initialize class com.minekube.connect.util.ClassNames}, reported as missing
 * {@code ServerLoginPacketListenerImpl#startClientVerification(GameProfile)}).
 *
 * <p>{@code ClassNames} runs its static initializer for real: each test compiles a throwaway
 * stub server with the exact class/member shape of the server flavour under test and loads
 * {@code com.minekube.connect.util.*} in a child-first loader over it.
 */
class ClassNamesPostLoginFlowTest {
    private static final String LOGIN_LISTENER = "net.minecraft.server.network.ServerLoginPacketListenerImpl";
    private static final String SERVER_NAME = "Paper";
    private static final String MINECRAFT_VERSION = "26.4.1";
    private static final String BUKKIT_VERSION = "26.4.1.build.90-beta";

    private Server previousServer;

    @BeforeEach
    void installPaperServer() throws Exception {
        previousServer = Bukkit.getServer();
        Server server = mock(Server.class);
        lenient().when(server.getName()).thenReturn(SERVER_NAME);
        lenient().when(server.getVersion()).thenReturn("git-Paper-90 (MC: " + MINECRAFT_VERSION + ")");
        lenient().when(server.getBukkitVersion()).thenReturn(BUKKIT_VERSION);
        lenient().when(server.getLogger()).thenReturn(Logger.getLogger(SERVER_NAME));
        setBukkitServer(server);
    }

    @AfterEach
    void restoreServer() throws Exception {
        setBukkitServer(previousServer);
    }

    /**
     * {@code Bukkit.setServer} refuses a second call (singleton); the field is the only way to
     * swap the server per test while other tests in this JVM may already have installed one.
     */
    private static void setBukkitServer(Server server) throws Exception {
        Field field = Bukkit.class.getDeclaredField("server");
        field.setAccessible(true);
        field.set(null, server);
    }

    @Test
    void paper264ShapeResolvesTheRenamedOfflineVerificationEntryPoint() throws Exception {
        try (StubServer server = StubServer.compile(
                "private void startOfflineClientVerification(GameProfile profile) {"
                        + " this.resolvedUserProfile = profile; }", true)) {
            Class<?> classNames = server.loadClassNames();
            Method start = (Method) staticField(classNames, "START_CLIENT_VERIFICATION");
            assertEquals("startOfflineClientVerification", start.getName(),
                    "26.4+ must resolve the renamed offline verification entry point");
            assertTrue(start.getParameterTypes()[0] == GameProfile.class);
            assertTrue((Boolean) staticField(classNames, "IS_POST_LOGIN_HANDLER"));

            // Paper 26.4+ also dropped org.spigotmc.SpigotConfig: bungeecord forwarding is read
            // from the paper config (proxies.bungeeCord.enabled) like velocity.
            BooleanSupplier bungee = (BooleanSupplier) staticField(classNames, "BUNGEE_SUPPORT");
            assertNotNull(bungee, "26.4+ must resolve bungeecord forwarding from the paper config");
            assertTrue(bungee.getAsBoolean(), "bungeeCord.enabled=true must be reported");

            // The resolved method is the one the connector actually invokes on the login
            // listener: it must install the profile Paper then finishes the login for.
            Class<?> listenerClass = server.loader.loadClass(LOGIN_LISTENER);
            Object listener = listenerClass.getDeclaredConstructor().newInstance();
            GameProfile profile = new GameProfile(UUID.randomUUID(), "P264Player");
            start.invoke(listener, profile);
            Field resolved = listenerClass.getDeclaredField("resolvedUserProfile");
            resolved.setAccessible(true);
            assertSame(profile, resolved.get(listener));
        }
    }

    @Test
    void legacyPaperShapeStillResolvesStartClientVerification() throws Exception {
        try (StubServer server = StubServer.compile(
                "private void startClientVerification(GameProfile profile) {"
                        + " this.resolvedUserProfile = profile; }", false)) {
            Class<?> classNames = server.loadClassNames();
            Method start = (Method) staticField(classNames, "START_CLIENT_VERIFICATION");
            assertEquals("startClientVerification", start.getName(),
                    "1.20.4-26.3 servers must keep resolving the old name");

            BooleanSupplier bungee = (BooleanSupplier) staticField(classNames, "BUNGEE_SUPPORT");
            assertNotNull(bungee);
            assertTrue(bungee.getAsBoolean(), "SpigotConfig#bungee=true must be reported");
        }
    }

    @Test
    void obfuscatedSpigotShapeStillResolvesB() throws Exception {
        try (StubServer server = StubServer.compile(
                "private void b(GameProfile profile) {"
                        + " this.resolvedUserProfile = profile; }", false)) {
            Class<?> classNames = server.loadClassNames();
            Method start = (Method) staticField(classNames, "START_CLIENT_VERIFICATION");
            assertEquals("b", start.getName());
        }
    }

    @Test
    void missingEntryPointNamesEveryCandidateIncludingThe264Rename() throws Exception {
        try (StubServer server = StubServer.compile("", true)) {
            assertThrows(ExceptionInInitializerError.class, server::loadClassNames);

            Class<?> diagnostics = server.loader.loadClass(NmsDiagnostics.class.getName());
            Method initializationFailure = diagnostics.getDeclaredMethod("initializationFailure");
            String message = (String) initializationFailure.invoke(null);
            assertNotNull(message, "the static-init failure must stay readable");
            assertTrue(message.contains("startClientVerification(GameProfile)"), message);
            assertTrue(message.contains("startOfflineClientVerification(GameProfile)"), message);
            assertTrue(message.contains("LoginListener#b(GameProfile)"), message);
            assertTrue(message.contains(BUKKIT_VERSION), message);
        }
    }

    private static Object staticField(Class<?> clazz, String name) throws Exception {
        Field field = clazz.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(null);
    }

    /**
     * A stub server (Bukkit/CraftBukkit/NMS class shapes) compiled at test runtime into a private
     * directory and loaded child-first, so {@link ClassNames} initializes against exactly the
     * shape under test without adding NMS classes to the shared test classpath.
     */
    private static final class StubServer implements AutoCloseable {
        final Path classesDir;
        final URLClassLoader loader;

        private StubServer(Path classesDir, URLClassLoader loader) {
            this.classesDir = classesDir;
            this.loader = loader;
        }

        static StubServer compile(String verificationMethod, boolean modernPaper) throws Exception {
            Path root = Files.createTempDirectory("connect-nms-stub-");
            Path sources = root.resolve("src");
            Path out = root.resolve("classes");
            Files.createDirectories(out);

            for (Map.Entry<String, String> source : stubSources(verificationMethod, modernPaper).entrySet()) {
                Path file = sources.resolve(source.getKey());
                Files.createDirectories(file.getParent());
                Files.write(file, source.getValue().getBytes(StandardCharsets.UTF_8));
            }

            JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
            assertNotNull(compiler, "tests must run on a JDK");
            List<String> arguments = new ArrayList<>();
            arguments.add("-d");
            arguments.add(out.toString());
            arguments.add("-classpath");
            arguments.add(System.getProperty("java.class.path"));
            arguments.add("-nowarn");
            for (String relative : stubSources(verificationMethod, modernPaper).keySet()) {
                arguments.add(sources.resolve(relative).toString());
            }
            int rc = compiler.run(null, null, null, arguments.toArray(new String[0]));
            assertEquals(0, rc, "stub server sources must compile");

            List<URL> urls = new ArrayList<>();
            urls.add(out.toUri().toURL());
            urls.addAll(classPathUrls());
            return new StubServer(out, new ChildFirstLoader(urls.toArray(new URL[0]),
                    ClassNamesPostLoginFlowTest.class.getClassLoader()));
        }

        Class<?> loadClassNames() throws Exception {
            return Class.forName(ClassNames.class.getName(), true, loader);
        }

        @Override
        public void close() throws Exception {
            loader.close();
        }

        private static List<URL> classPathUrls() {
            List<URL> urls = new ArrayList<>();
            for (String entry : System.getProperty("java.class.path", "").split(File.pathSeparator)) {
                if (entry.isEmpty()) {
                    continue;
                }
                try {
                    urls.add(new File(entry).toURI().toURL());
                } catch (MalformedURLException ignored) {
                    // Skip unusable entries; the parent loader remains the fallback.
                }
            }
            return urls;
        }

        private static Map<String, String> stubSources(String verificationMethod, boolean modernPaper) {
            Map<String, String> sources = new LinkedHashMap<>();
            sources.put("net/minecraft/server/MinecraftServer.java",
                    "package net.minecraft.server;\n"
                            + "public class MinecraftServer {}\n");
            sources.put("net/minecraft/server/network/ServerConnectionListener.java",
                    "package net.minecraft.server.network;\n"
                            + "public class ServerConnectionListener {}\n");
            sources.put("net/minecraft/network/protocol/handshake/ClientIntent.java",
                    "package net.minecraft.network.protocol.handshake;\n"
                            + "public enum ClientIntent { LOGIN }\n");
            sources.put("net/minecraft/network/protocol/handshake/ClientIntentionPacket.java",
                    "package net.minecraft.network.protocol.handshake;\n"
                            + "public class ClientIntentionPacket {\n"
                            + "    private final int protocolVersion;\n"
                            + "    private final String hostName;\n"
                            + "    private final int port;\n"
                            + "    private final ClientIntent intention;\n"
                            + "    public ClientIntentionPacket(int protocolVersion, String hostName, int port,"
                            + " ClientIntent intention) {\n"
                            + "        this.protocolVersion = protocolVersion;\n"
                            + "        this.hostName = hostName;\n"
                            + "        this.port = port;\n"
                            + "        this.intention = intention;\n"
                            + "    }\n"
                            + "}\n");
            sources.put("net/minecraft/network/protocol/login/ServerboundHelloPacket.java",
                    "package net.minecraft.network.protocol.login;\n"
                            + "import java.util.UUID;\n"
                            + "public record ServerboundHelloPacket(String name, UUID profileId) {}\n");
            sources.put("net/minecraft/network/Connection.java",
                    "package net.minecraft.network;\n"
                            + "import io.netty.channel.ChannelHandlerContext;\n"
                            + "import java.net.SocketAddress;\n"
                            + "import java.util.UUID;\n"
                            + "public class Connection {\n"
                            + "    public SocketAddress address;\n"
                            + "    private Object packetListener;\n"
                            + "    private Object spoofedUUID;\n"
                            + "    private Object spoofedProfile;\n"
                            + "    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {}\n"
                            + "}\n");
            sources.put("net/minecraft/server/network/ServerLoginPacketListenerImpl.java",
                    "package net.minecraft.server.network;\n"
                            + "import com.mojang.authlib.GameProfile;\n"
                            + "public class ServerLoginPacketListenerImpl {\n"
                            + "    private GameProfile resolvedUserProfile;\n"
                            + "    private int velocityLoginMessageId = -1;\n"
                            + "    private boolean iKnowThisMayNotBeTheBestIdeaButPleaseDisableUsernameValidation;\n"
                            + "    private GameProfile callPlayerPreLoginEvents(GameProfile profile) {"
                            + " return profile; }\n"
                            + "    " + verificationMethod + "\n"
                            + "    private void disconnect(String reason) {}\n"
                            + "}\n");
            sources.put("org/bukkit/craftbukkit/CraftServer.java",
                    "package org.bukkit.craftbukkit;\n"
                            + "public class CraftServer {}\n");
            sources.put("org/bukkit/craftbukkit/CraftOfflinePlayer.java",
                    "package org.bukkit.craftbukkit;\n"
                            + "import com.mojang.authlib.GameProfile;\n"
                            + "public class CraftOfflinePlayer {\n"
                            + "    public CraftOfflinePlayer(CraftServer server, GameProfile profile) {}\n"
                            + "}\n");
            sources.put("org/bukkit/craftbukkit/entity/CraftPlayer.java",
                    "package org.bukkit.craftbukkit.entity;\n"
                            + "import com.mojang.authlib.GameProfile;\n"
                            + "public class CraftPlayer {\n"
                            + "    public GameProfile getProfile() { return null; }\n"
                            + "}\n");
            if (modernPaper) {
                sources.put("io/papermc/paper/configuration/GlobalConfiguration.java",
                        "package io.papermc.paper.configuration;\n"
                                + "public class GlobalConfiguration {\n"
                                + "    public static GlobalConfiguration instance = new GlobalConfiguration();\n"
                                + "    public Proxies proxies = new Proxies();\n"
                                + "    public static GlobalConfiguration get() { return instance; }\n"
                                + "    public static class Proxies {\n"
                                + "        public BungeeCord bungeeCord = new BungeeCord();\n"
                                + "        public Velocity velocity = new Velocity();\n"
                                + "    }\n"
                                + "    public static class BungeeCord { public boolean enabled = true; }\n"
                                + "    public static class Velocity { public boolean enabled = true; }\n"
                                + "}\n");
            } else {
                sources.put("org/spigotmc/SpigotConfig.java",
                        "package org.spigotmc;\n"
                                + "public class SpigotConfig {\n"
                                + "    public static boolean bungee = true;\n"
                                + "}\n");
            }
            return sources;
        }
    }

    /**
     * Loads {@code com.minekube.connect.util.*} and the stub server packages from the front of
     * the search path (fresh copies per test), while {@code org.bukkit.*} and
     * {@code com.mojang.authlib.*} stay parent-loaded so the installed mock server and
     * {@link GameProfile} are the ones {@code ClassNames} sees.
     */
    private static final class ChildFirstLoader extends URLClassLoader {
        private static final String[] CHILD_FIRST_PREFIXES = {
                "com.minekube.connect.util.",
                "net.minecraft.",
                "org.bukkit.craftbukkit.",
                "org.spigotmc.",
                "io.papermc.paper.configuration.",
        };

        ChildFirstLoader(URL[] urls, ClassLoader parent) {
            super(urls, parent);
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            synchronized (getClassLoadingLock(name)) {
                Class<?> loaded = findLoadedClass(name);
                if (loaded == null && startsWithChildFirstPrefix(name)) {
                    try {
                        loaded = findClass(name);
                    } catch (ClassNotFoundException ignored) {
                        loaded = null;
                    }
                }
                if (loaded == null) {
                    loaded = super.loadClass(name, false);
                }
                if (resolve) {
                    resolveClass(loaded);
                }
                return loaded;
            }
        }

        private static boolean startsWithChildFirstPrefix(String name) {
            for (String prefix : CHILD_FIRST_PREFIXES) {
                if (name.startsWith(prefix)) {
                    return true;
                }
            }
            return false;
        }
    }
}
