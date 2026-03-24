package com.jhola.proxy.local.util;

import java.util.logging.*;

public class CondLogger {
    private final Logger logger;
    private final int verbosity;
    
    public static final int CRITICAL = 50;
    public static final int ERROR = 40;
    public static final int WARNING = 30;
    public static final int INFO = 20;
    public static final int DEBUG = 10;
    public static final int NOTSET = 0;
    
    public CondLogger(Logger logger, int verbosity) {
        this.logger = logger;
        this.verbosity = verbosity;
    }
    
    public boolean critical(String format, Object... args) {
        if (CRITICAL >= verbosity) {
            logger.logp(Level.SEVERE, "", "", format(format, args));
            return true;
        }
        return false;
    }
    
    public boolean error(String format, Object... args) {
        if (ERROR >= verbosity) {
            logger.logp(Level.SEVERE, "", "", format(format, args));
            return true;
        }
        return false;
    }
    
    public boolean warning(String format, Object... args) {
        if (WARNING >= verbosity) {
            logger.logp(Level.WARNING, "", "", format(format, args));
            return true;
        }
        return false;
    }
    
    public boolean info(String format, Object... args) {
        if (INFO >= verbosity) {
            logger.logp(Level.INFO, "", "", format(format, args));
            return true;
        }
        return false;
    }
    
    public boolean debug(String format, Object... args) {
        if (DEBUG >= verbosity) {
            logger.logp(Level.FINE, "", "", format(format, args));
            return true;
        }
        return false;
    }
    
    private String format(String format, Object... args) {
        if (args.length == 0) return format;
        return String.format(format, args);
    }
}