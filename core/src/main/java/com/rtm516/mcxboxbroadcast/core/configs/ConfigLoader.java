package com.rtm516.mcxboxbroadcast.core.configs;

import org.spongepowered.configurate.CommentedConfigurationNode;
import org.spongepowered.configurate.ConfigurationNode;
import org.spongepowered.configurate.ConfigurateException;
import org.spongepowered.configurate.interfaces.InterfaceDefaultOptions;
import org.spongepowered.configurate.transformation.ConfigurationTransformation;
import org.spongepowered.configurate.transformation.TransformAction;
import org.spongepowered.configurate.yaml.NodeStyle;
import org.spongepowered.configurate.yaml.YamlConfigurationLoader;

import java.io.File;
import java.util.Arrays;

import static org.spongepowered.configurate.NodePath.path;
import static org.spongepowered.configurate.transformation.TransformAction.remove;
import static org.spongepowered.configurate.transformation.TransformAction.rename;

public class ConfigLoader {
    private static final ConfigurationTransformation.Versioned TRANSFORMER = ConfigurationTransformation.versionedBuilder()
        .versionKey("config-version")
        .addVersion(2, ConfigurationTransformation.builder()
            // Extension only settings
            .addAction(path("remote-address"), moveTo("session"))
            .addAction(path("remote-port"), moveTo("session"))
            .addAction(path("update-interval"), moveTo("session"))

            // Shared settings
            .addAction(path("slack-webhook"), rename("notifications"))
            .addAction(path("friend-sync", "should-expire"), renameAndMove("friend-sync", "expiry", "enabled"))
            .addAction(path("friend-sync", "expire-days"), renameAndMove("friend-sync", "expiry", "days"))
            .addAction(path("friend-sync", "expire-check"), renameAndMove("friend-sync", "expiry", "check"))

            .build())
        .addVersion(3, ConfigurationTransformation.empty())
        .addVersion(4, ConfigurationTransformation.empty())
        .addVersion(5, ConfigurationTransformation.builder()
            .addAction(path("friend-sync", "auto-follow"), rename("auto-friend"))
            .addAction(path("friend-sync", "auto-unfollow"), remove())
            .build())
        .addVersion(6, ConfigurationTransformation.builder()
            .addAction(path("session", "ice-port-range"), remove())
            .build())
        .addVersion(7, ConfigurationTransformation.builder()
            .addAction(path("session"), (path, value) -> {
                ConfigurationNode sessionInfo = value.node("session-info");
                if (sessionInfo.hasChild("ip")) {
                    // Standalone, the server address moved out of session-info
                    value.node("remote-address").set(sessionInfo.node("ip").raw());
                    value.node("remote-port").set(sessionInfo.node("port").raw());
                    sessionInfo.removeChild("ip");
                    sessionInfo.removeChild("port");
                } else {
                    // Extension, these were the public address to broadcast so reset them to auto
                    value.removeChild("remote-address");
                    value.removeChild("remote-port");
                }
                return null;
            })
            .build())
        .addVersion(8, ConfigurationTransformation.empty())
        .addVersion(9, ConfigurationTransformation.builder()
            .addAction(path("session", "web-query-fallback"), remove())
            .build())
        .build();

    public static CoreConfig loadConfig(File configFile) throws ConfigurateException {
        YamlConfigurationLoader loader = createLoader(configFile);

        CommentedConfigurationNode node = loader.load();
        boolean originallyEmpty = !configFile.exists() || node.isNull();

        int currentVersion = TRANSFORMER.version(node);
        TRANSFORMER.apply(node);
        int newVersion = TRANSFORMER.version(node);

        CoreConfig config = node.get(CoreConfig.class);

        if (originallyEmpty || currentVersion != newVersion) {
            // Keep ordering
            CommentedConfigurationNode newRoot = CommentedConfigurationNode.root(loader.defaultOptions());
            newRoot.set(config);

            loader.save(newRoot);
        }

        return config;
    }

    private static YamlConfigurationLoader createLoader(File configFile) {
        return YamlConfigurationLoader.builder()
            .file(configFile)
            .indent(2)
            .nodeStyle(NodeStyle.BLOCK)
            .defaultOptions(InterfaceDefaultOptions::addTo)
            .build();
    }

    private static TransformAction renameAndMove(String... newPath) {
        return ((path, value) -> Arrays.stream(newPath).toArray());
    }

    private static TransformAction moveTo(String... newPath) {
        return (path, value) -> {
            Object[] arr = path.array();
            if (arr.length == 0) {
                throw new ConfigurateException(value, "The root node cannot be renamed!");
            } else {
                // create a new array with space for newPath segments + the original last segment
                Object[] result = new Object[newPath.length + 1];
                System.arraycopy(newPath, 0, result, 0, newPath.length);
                result[newPath.length] = arr[arr.length - 1];
                return result;
            }
        };
    }
}
