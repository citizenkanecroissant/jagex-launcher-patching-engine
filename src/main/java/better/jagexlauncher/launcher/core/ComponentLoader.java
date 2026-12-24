package better.jagexlauncher.launcher.core;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;

/**
 * Loads one stored component jar. It sees the engine's classes but not the other plugin jars on the
 * classpath, because two plugins can have the same class and resource names.
 */
public final class ComponentLoader extends URLClassLoader {

    private static final String ENGINE_PACKAGE = "better.jagexlauncher.launcher.";

    public ComponentLoader(Path jar) throws java.io.IOException {
        super(new URL[] {jar.toUri().toURL()}, ClassLoader.getPlatformClassLoader());
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
        return name.startsWith(ENGINE_PACKAGE)
            ? ComponentLoader.class.getClassLoader().loadClass(name)
            : super.loadClass(name, resolve);
    }
}
