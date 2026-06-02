package com.filetransfer.core;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

public final class Logger {

    private static final DateTimeFormatter FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private Logger() {}

    public static void info(String msg) {
        System.out.println("[" + ts() + "] INFO  " + msg);
    }

    public static void warn(String msg) {
        System.err.println("[" + ts() + "] WARN  " + msg);
    }

    public static void error(String msg) {
        System.err.println("[" + ts() + "] ERROR " + msg);
    }

    public static void error(String msg, Throwable t) {
        System.err.println("[" + ts() + "] ERROR " + msg + ": " + t.getMessage());
    }

    private static String ts() {
        return LocalDateTime.now().format(FMT);
    }
}
