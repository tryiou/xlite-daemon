package io.xlite.daemon.app.util;

import com.google.common.base.Splitter;

import java.io.IOException;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.logging.LogManager;
import java.util.logging.Logger;

public class XRouterConfiguration {
    private static final LogManager LOGMANAGER = LogManager.getLogManager();
    private static final Logger LOGGER = LOGMANAGER.getLogger(Logger.GLOBAL_LOGGER_NAME);

    /** What a node that declared no limit means: the node itself reads {@code <= 0} as no limit. */
    public static final int UNDECLARED_CLIENT_REQUEST_LIMIT = -1;

    private final String rawXRouterConfig;
    private final HashMap<String, Double> feeMap = new HashMap<>();
    private final ArrayList<String> supportedWallets = new ArrayList<>();
    private String feeAddress;
    private int timeout;
    private int blockLimit;
    private String host;
    private int port;
    private boolean tls;
    private int clientRequestLimit = UNDECLARED_CLIENT_REQUEST_LIMIT;

    private static final Map<String, Class<?>> PLUGIN_PARAM_TYPES =
            Map.of(
                    "string", String.class,
                    "int", Integer.class,
                    "bool", Boolean.class);

    public static String getStringByClass(Class clazz) {
        for (Map.Entry<String, Class<?>> entry : PLUGIN_PARAM_TYPES.entrySet()) {
            if (entry.getValue().equals(clazz)) {
                return entry.getKey();
            }
        }
        return null;
    }

    /** A plugin this node serves; the fee is whatever that node declared, else its Main fee. */
    public static class XRouterPluginConfiguration {
        private final String rawPluginConfig;
        private final String pluginName;

        private final List<Class> paramTypes = new ArrayList<>();
        private final Map<String, String> settings = new HashMap<>();
        private int clientRequestLimit = UNDECLARED_CLIENT_REQUEST_LIMIT;

        public XRouterPluginConfiguration(String pluginName, String rawPluginConfig) {
            this.pluginName = pluginName;
            this.rawPluginConfig = rawPluginConfig;
        }

        public void parsePluginConfig() {
            Properties properties;
            try {
                properties = getPluginProperties(rawPluginConfig);
            } catch (IOException e) {
                LOGGER.warning(() ->
                        "[xrouter-config] Failed to parse plugin config for "
                                + pluginName
                                + ": "
                                + e.getMessage());
                return;
            }
            applyParameters(properties);
            for (String name : properties.stringPropertyNames()) {
                settings.put(name, properties.getProperty(name).trim());
            }
            clientRequestLimit =
                    properties.containsKey("clientrequestlimit")
                            ? Integer.parseInt(properties.getProperty("clientrequestlimit").trim())
                            : UNDECLARED_CLIENT_REQUEST_LIMIT;
            logParsedConfig();
        }

        private void applyParameters(Properties properties) {
            if (!properties.containsKey("parameters") && !properties.containsKey("paramsType")) {
                LOGGER.finer("[xrouter-plugin-config-parser] ERROR: Plugin has no parameters!");
                return;
            }
            String declared =
                    properties.getProperty("parameters", properties.getProperty("paramsType", ""));
            for (String rawParamType : Splitter.on(',').split(declared)) {
                if (!rawParamType.isEmpty()) {
                    paramTypes.add(requireKnownParamType(rawParamType));
                }
            }
        }

        private static Class requireKnownParamType(String rawParamType) {
            Class<?> type = PLUGIN_PARAM_TYPES.get(rawParamType);
            if (type == null) {
                LOGGER.finer(() ->
                        "[xrouter-plugin-config-parser] ERROR: Invalid/unsupported plugin"
                                + " parameter type: "
                                + rawParamType
                                + ". Failing.");
                throw new IllegalArgumentException(
                        "Invalid/unsupported plugin parameter type: " + rawParamType);
            }
            return type;
        }

        private void logParsedConfig() {
            LOGGER.finer(() ->
                    "[xrouter-plugin-config-parser] Processing '" + pluginName + "' complete.");
            LOGGER.finer(() ->
                    "[xrouter-plugin-config-parser] DEBUG: "
                            + pluginName
                            + ": fee = "
                            + declaredFee());
            for (int i = 0; i < paramTypes.size(); i++) {
                final int position = i;
                LOGGER.finer(() ->
                        "Parameter " + position + ":\t" + paramTypes.get(position).getSimpleName());
            }
            LOGGER.finer(() ->
                    "[xrouter-plugin-config-parser] DEBUG: "
                            + pluginName
                            + ": clientRequestLimit = "
                            + clientRequestLimit);
        }

        private static Properties getPluginProperties(String rawConfig) throws IOException {
            String toRead = rawConfig.replace("\\n", "\n");

            Properties properties = new Properties();
            properties.load(new StringReader(toRead));
            return properties;
        }

        public String getPluginName() {
            return pluginName;
        }

        /** A read-only view of the plugin's declared parameter types. */
        public List<Class> getParamTypes() {
            return Collections.unmodifiableList(paramTypes);
        }

        /** The fee this node declared for the plugin, or empty when it declared none. */
        public java.util.OptionalDouble declaredFee() {
            String value = settings.get("fee");
            if (value == null || value.isEmpty()) {
                return java.util.OptionalDouble.empty();
            }
            try {
                return java.util.OptionalDouble.of(Double.parseDouble(value));
            } catch (NumberFormatException e) {
                LOGGER.warning(
                        () -> "[xrouter-config] Invalid fee '" + value + "' for " + pluginName);
                return java.util.OptionalDouble.empty();
            }
        }

        public int getClientRequestLimit() {
            return clientRequestLimit;
        }
    }

    public XRouterConfiguration(String rawXRouterConfig) {
        this.rawXRouterConfig = rawXRouterConfig;
    }

    public void parseConfig() {
        Map<String, Properties> properties = getProperties(rawXRouterConfig);

        if (properties == null) {
            return;
        }

        LOGGER.finer(() -> "[xrouter-config-parser] DEBUG: Properties: " + properties.toString());

        Properties main = properties.get("Main");
        if (main == null) {
            LOGGER.warning("[xrouter-config] No [Main] section; XRouter stays unconfigured.");
            return;
        }

        String wallets = (String) main.get("wallets");
        if (wallets != null) {
            for (String wallet : wallets.split(",", -1)) {
                String ticker = wallet.trim();
                if (!ticker.isEmpty()) {
                    supportedWallets.add(ticker);
                }
            }
        }
        timeout = parseInt(main, "timeout");
        blockLimit = parseInt(main, "blocklimit");
        feeAddress = (String) main.get("paymentaddress");
        String configuredHost = (String) main.get("host");
        host = configuredHost == null ? null : configuredHost.trim();
        port = parseInt(main, "port");
        tls = parseBoolean(main, "tls");
        clientRequestLimit = parseInt(main, "clientrequestlimit", UNDECLARED_CLIENT_REQUEST_LIMIT);

        for (Map.Entry<String, Properties> entry : properties.entrySet()) {
            String fee = (String) entry.getValue().get("fee");
            if (fee != null) {
                feeMap.put(entry.getKey(), Double.parseDouble(fee.trim()));
            }
        }

        LOGGER.finer("[xrouter-config-parser] Processing complete.");
    }

    /**
     * The fee this node charges for one command, resolved the way the node resolves it: {@code
     * Main.fee}, then {@code <command>.fee}, then {@code <service>.fee}, then {@code
     * <service>::<command>.fee}. The service is the ticker for a wallet command.
     */
    public double commandFee(String command, String service) {
        double fee = mainFee();
        fee = feeMap.getOrDefault(command, fee);
        if (service != null && !service.isEmpty()) {
            fee = feeMap.getOrDefault(service, fee);
            fee = feeMap.getOrDefault(service + "::" + command, fee);
        }
        return fee;
    }

    /** The node's default fee, applied when no command or service section overrides it. */
    public double mainFee() {
        return feeMap.getOrDefault("Main", 0.0);
    }

    private static int parseInt(Properties properties, String key) {
        return parseInt(properties, key, 0);
    }

    private static int parseInt(Properties properties, String key, int missing) {
        String value = (String) properties.get(key);
        if (value == null) {
            return missing;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            LOGGER.warning(() -> "[xrouter-config] Invalid " + key + " value '" + value + "'");
            return missing;
        }
    }

    private static boolean parseBoolean(Properties properties, String key) {
        String value = (String) properties.get(key);
        if (value == null) {
            return false;
        }
        String trimmed = value.trim();
        return "1".equals(trimmed) || "true".equalsIgnoreCase(trimmed);
    }

    /** A read-only view of the wallets this node advertises. */
    public List<String> getSupportedWallets() {
        return Collections.unmodifiableList(supportedWallets);
    }

    public String getFeeAddress() {
        return feeAddress;
    }

    public int getBlockLimit() {
        return blockLimit;
    }

    public int getTimeout() {
        return timeout;
    }

    public String getHost() {
        return host;
    }

    public int getPort() {
        return port;
    }

    public boolean isTls() {
        return tls;
    }

    /**
     * The per-command spacing this node published in {@code [Main]}, or {@link
     * #UNDECLARED_CLIENT_REQUEST_LIMIT} when it published none.
     */
    public int getClientRequestLimit() {
        return clientRequestLimit;
    }

    /**
     * Splits an INI document into its sections and hands each body to {@link Properties#load}, so
     * escaping and continuation rules stay the JDK's. A section must open with a bracketed line;
     * text before the first header is ignored.
     */
    private static Map<String, Properties> parseINI(String toRead) throws IOException {
        Map<String, Properties> result = new LinkedHashMap<>();
        String section = null;
        StringBuilder body = new StringBuilder();

        for (String line : toRead.split("\r?\n", -1)) {
            String trimmed = line.trim();
            if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
                if (section != null) {
                    result.put(section, loadSection(body.toString()));
                }
                section = trimmed.substring(1, trimmed.length() - 1);
                body.setLength(0);
            } else if (section != null) {
                body.append(line).append('\n');
            }
        }
        if (section != null) {
            result.put(section, loadSection(body.toString()));
        }
        return result;
    }

    private static Properties loadSection(String body) throws IOException {
        Properties properties = new Properties();
        properties.load(new StringReader(body));
        return properties;
    }

    private static Map<String, Properties> getProperties(String rawConfig) {
        String formatted = rawConfig.replace("\\n", "\n");

        Map<String, Properties> properties;

        try {
            properties = parseINI(formatted);
        } catch (IOException e) {
            LOGGER.warning(
                    () -> "[xrouter-config] Failed to parse XRouter config: " + e.getMessage());
            return null;
        }

        return properties;
    }
}
