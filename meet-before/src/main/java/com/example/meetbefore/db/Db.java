package com.example.meetbefore.db;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;

/**
 * 数据库连接工厂（纯 JDBC，无连接池）。
 * 服务与 MySQL 同机部署，连接开销很小；需要时可直接替换为连接池。
 */
public final class Db {

    private static String url;
    private static String user;
    private static String password;

    private Db() {
    }

    public static void init(String host, int port, String database, String dbUser, String dbPassword) {
        // 兼容 mysql-connector 8.x 与 5.1.x
        try {
            Class.forName("com.mysql.cj.jdbc.Driver");
        } catch (ClassNotFoundException e) {
            try {
                Class.forName("com.mysql.jdbc.Driver");
            } catch (ClassNotFoundException ignored) {
                // 交给 DriverManager 自动发现
            }
        }
        url = "jdbc:mysql://" + host + ":" + port + "/" + database
                + "?useUnicode=true&characterEncoding=UTF-8&useSSL=false"
                + "&connectTimeout=8000&socketTimeout=60000";
        user = dbUser;
        password = dbPassword;
    }

    public static Connection getConnection() throws SQLException {
        if (url == null) {
            throw new IllegalStateException("Db 未初始化");
        }
        return DriverManager.getConnection(url, user, password);
    }

    public static String getUrl() {
        return url;
    }
}
