// 【模块职责】只在部署者明确启用时寻找固定的可选实现。
// 【上游入口与下游输出】调用方传可信部署目录；关闭时不接触实现类或目录。
// 【线程模型与不变量】不缓存、不重试；每个上下文只开一次并负责关闭。
// 【安全修改指南】不允许外部配置实现类名、任意类加载源或报文触发。
package org.jfzr.physics.authored;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Objects;

public final class ScenePhysicsFactory {
    private static final String PROVIDER = "org.jfzr.physics.authored.PinnedScenePhysics";

    private ScenePhysicsFactory() {}

    public static ScenePhysics open(boolean enabled, Path deploymentDirectory) throws IOException {
        if (!enabled) {
            return null;
        }
        Path validatedDirectory = validateDeploymentDirectory(deploymentDirectory);
        try {
            Class<?> provider = Class.forName(PROVIDER, false, ScenePhysicsFactory.class.getClassLoader());
            if (!ScenePhysics.class.isAssignableFrom(provider)) {
                throw new IOException("Incompatible optional authored physics provider");
            }
            var method = provider.getMethod("open", Path.class);
            if (!Modifier.isStatic(method.getModifiers()) || method.getReturnType() != ScenePhysics.class) {
                throw new IOException("Incompatible optional authored physics factory");
            }
            return Objects.requireNonNull((ScenePhysics) method.invoke(null, validatedDirectory));
        } catch (UnsupportedClassVersionError ex) {
            throw new IOException("Authored physics requires Java 21 preview; launch with --enable-preview", ex);
        } catch (ClassNotFoundException ex) {
            throw new IOException("Explicitly enabled authored physics provider is absent from deployment", ex);
        } catch (InvocationTargetException ex) {
            throw startupFailure(ex.getCause());
        } catch (ReflectiveOperationException ex) {
            throw new IOException("Cannot call the optional authored physics factory", ex);
        }
    }

    private static Path validateDeploymentDirectory(Path deploymentDirectory) {
        if (deploymentDirectory == null) {
            throw new IllegalArgumentException("Explicit deployment directory required");
        }
        if (!deploymentDirectory.isAbsolute()) {
            throw new IllegalArgumentException("Deployment directory must be an absolute path: " + deploymentDirectory);
        }
        Path normalized = deploymentDirectory.normalize();
        if (!deploymentDirectory.equals(normalized)) {
            throw new IllegalArgumentException("Deployment directory must be normalized: " + deploymentDirectory);
        }
        if (!Files.exists(normalized, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("Deployment directory does not exist: " + normalized);
        }
        if (Files.isSymbolicLink(normalized)) {
            throw new IllegalArgumentException("Deployment directory must not be a symbolic link: " + normalized);
        }
        if (!Files.isDirectory(normalized, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("Deployment directory must be a real directory: " + normalized);
        }
        Path realPath;
        try {
            realPath = normalized.toRealPath();
        } catch (IOException ex) {
            throw new IllegalArgumentException("Deployment directory cannot be resolved: " + normalized, ex);
        }
        if (!normalized.equals(realPath)) {
            throw new IllegalArgumentException("Deployment directory must not traverse symbolic links: " + normalized);
        }
        return realPath;
    }

    private static IOException startupFailure(Throwable cause) {
        if (cause instanceof IOException io) {
            return io;
        }
        if (cause instanceof UnsupportedClassVersionError) {
            return new IOException("Authored physics requires Java 21 preview; launch with --enable-preview",
                cause);
        }
        if (cause instanceof Error fatal) {
            throw fatal;
        }
        return new IOException("Optional authored physics preflight rejected startup", cause);
    }
}
