package com.example.meetbefore.service;

import java.text.SimpleDateFormat;
import java.util.Date;

/** 极简日志：输出到 stdout，便于 systemd / nohup 收集 */
public final class Log {

    private static final SimpleDateFormat FMT = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS");

    private Log() {
    }

    public static void info(String msg) {
        print("INFO", msg);
    }

    public static void warn(String msg) {
        print("WARN", msg);
    }

    public static void error(String msg) {
        print("ERROR", msg);
    }

    private static void print(String level, String msg) {
        System.out.println("[" + FMT.format(new Date()) + "] [" + level + "] " + msg);
        System.out.flush();
    }
}
