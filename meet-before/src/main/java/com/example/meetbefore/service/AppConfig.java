package com.example.meetbefore.service;

/**
 * 运行配置：全部来自环境变量，未设置时使用默认值。
 */
public final class AppConfig {

    public final int serverPort;
    public final String dbHost;
    public final int dbPort;
    public final String dbName;
    public final String dbUser;
    public final String dbPassword;
    public final String apiKey;
    public final int maxTitles;
    public final int syncBatchSize;
    public final long syncIntervalMs;
    public final boolean ignoreNumericPrefix;
    public final boolean stripLeadingZeros;
    public final boolean fulltextEnabled;
    public final int likeMinLength;
    /** 旧服务(my-jwt)签发 JWT 用的 base64 密钥，用于校验前端登录态 */
    public final String jwtBase64Secret;

    private AppConfig() {
        this.serverPort = envInt("SERVER_PORT", 8081);
        this.dbHost = env("DB_HOST", "127.0.0.1");
        this.dbPort = envInt("DB_PORT", 3306);
        this.dbName = env("DB_NAME", "collect");
        this.dbUser = env("DB_USER", "root");
        this.dbPassword = env("DB_PASSWORD", "");
        this.apiKey = env("CRAWLER_API_KEY", "");
        this.maxTitles = envInt("CRAWLER_CHECK_MAX_TITLES", 2000);
        this.syncBatchSize = envInt("CRAWLER_SYNC_BATCH_SIZE", 1000);
        this.syncIntervalMs = envLong("CRAWLER_SYNC_INTERVAL_MS", 300000L);
        this.ignoreNumericPrefix = envBool("CRAWLER_MATCH_IGNORE_NUMERIC_PREFIX", false);
        this.stripLeadingZeros = envBool("CRAWLER_MATCH_STRIP_LEADING_ZEROS", false);
        this.fulltextEnabled = envBool("CRAWLER_MATCH_FULLTEXT_ENABLED", true);
        this.likeMinLength = envInt("CRAWLER_MATCH_LIKE_MIN_LENGTH", 4);
        // 不提供默认值：密钥必须通过环境变量 / config.env 注入
        this.jwtBase64Secret = env("JWT_BASE64_SECRET", "");
    }

    public static AppConfig load() {
        return new AppConfig();
    }

    private static String env(String key, String def) {
        String v = System.getenv(key);
        if (v == null || v.trim().isEmpty()) {
            v = System.getProperty(key);
        }
        return (v == null || v.trim().isEmpty()) ? def : v.trim();
    }

    private static int envInt(String key, int def) {
        try {
            return Integer.parseInt(env(key, String.valueOf(def)));
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static long envLong(String key, long def) {
        try {
            return Long.parseLong(env(key, String.valueOf(def)));
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static boolean envBool(String key, boolean def) {
        String v = env(key, String.valueOf(def));
        return "true".equalsIgnoreCase(v) || "1".equals(v) || "yes".equalsIgnoreCase(v);
    }
}
