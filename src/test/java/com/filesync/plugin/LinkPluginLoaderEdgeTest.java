package com.filesync.plugin;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Covers plugin loader failure handling branches. */
class LinkPluginLoaderEdgeTest {

    @TempDir Path tempDir;

    @Test
    void corruptProviderInJarIsReportedAndSkipped() throws Exception {
        Path jar = tempDir.resolve("broken-provider.jar");
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new JarEntry("META-INF/services/com.filesync.plugin.LinkPlugin"));
            out.write("no.such.Provider\n".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        Path pluginsDir = Files.createDirectory(tempDir.resolve("plugins"));
        Files.copy(jar, pluginsDir.resolve("broken-provider.jar"));

        List<LinkPlugin> plugins =
                LinkPluginLoader.loadFromDirectory(
                        pluginsDir, ClassLoader.getPlatformClassLoader());

        assertTrue(plugins.isEmpty());
    }

    @Test
    void closeQuietlySwallowsIOException() throws Exception {
        URLClassLoader loader =
                new URLClassLoader(new URL[0], null) {
                    @Override
                    public void close() throws IOException {
                        throw new IOException("close boom");
                    }
                };
        Method closeQuietly =
                LinkPluginLoader.class.getDeclaredMethod("closeQuietly", URLClassLoader.class);
        closeQuietly.setAccessible(true);
        closeQuietly.invoke(null, loader);
    }
}
