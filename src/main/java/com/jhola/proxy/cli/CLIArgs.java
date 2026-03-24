package com.jhola.proxy.cli;

import java.time.Duration;
import java.util.*;

public class CLIArgs {
    public static final String HOLA_EXT_STORE_ID = "gkojfkhlekighikafcpjkiklfbnlmeio";

    // CLI argument fields
    public String extVer = "";
    public String country = "us";
    public boolean listCountries = false;
    public boolean listProxies = false;
    public boolean useTrial = true;  // inverted from dontUseTrial
    public int limit = 3;
    public String bindAddress = "127.0.0.1:8080";
    public int verbosity = 20;
    public Duration timeout = Duration.ofSeconds(35);
    public Duration rotate = Duration.ofHours(48);
    public Duration backoffInitial = Duration.ofSeconds(3);
    public Duration backoffDeadline = Duration.ofMinutes(5);
    public int initRetries = 0;
    public Duration initRetryInterval = Duration.ofSeconds(5);
    public String proxyType = "direct";
    public List<String> resolver = new ArrayList<>(Arrays.asList(
        "https://1.1.1.3/dns-query",
        "https://8.8.8.8/dns-query",
        "https://dns.google/dns-query",
        "https://security.cloudflare-dns.com/dns-query",
        "https://fidelity.vm-0.com/q",
        "https://wikimedia-dns.org/dns-query",
        "https://dns.adguard-dns.com/dns-query",
        "https://dns.quad9.net/dns-query",
        "https://doh.cleanbrowsing.org/doh/adult-filter/"
    ));
    public String forcePortField = "";
    public boolean showVersion = false;
    public String upstreamProxy = "";
    public String caFile = "";
    public String userAgent = null;
    public boolean hideSNI = true;
    public boolean showHelp = false;
    public boolean unproxiedVersionCheck = false;

    private static final Map<String, String> LONG_OPTIONS = new LinkedHashMap<>();
    static {
        LONG_OPTIONS.put("ext-ver", "extension version to mimic in requests");
        LONG_OPTIONS.put("force-port-field", "force specific port field/num");
        LONG_OPTIONS.put("country", "desired proxy location (default: us)");
        LONG_OPTIONS.put("list-countries", "list available countries and exit");
        LONG_OPTIONS.put("list-proxies", "output proxy list and exit");
        LONG_OPTIONS.put("limit", "amount of proxies in retrieved list (default: 3)");
        LONG_OPTIONS.put("bind-address", "HTTP proxy listen address (default: 127.0.0.1:8080)");
        LONG_OPTIONS.put("verbosity", "logging verbosity (10-debug, 20-info, 30-warning, 40-error, 50-critical)");
        LONG_OPTIONS.put("timeout", "timeout for network operations (default: 35s)");
        LONG_OPTIONS.put("rotate", "rotate user ID once per given period (default: 48h)");
        LONG_OPTIONS.put("backoff-initial", "initial average backoff delay for zgettunnels (default: 3s)");
        LONG_OPTIONS.put("backoff-deadline", "total duration of zgettunnels method attempts (default: 5m)");
        LONG_OPTIONS.put("init-retries", "number of attempts for initialization steps (default: 0)");
        LONG_OPTIONS.put("init-retry-interval", "delay between initialization retries (default: 5s)");
        LONG_OPTIONS.put("proxy-type", "proxy type: direct or lum (default: direct)");
        LONG_OPTIONS.put("resolver", "comma-separated list of DNS/DoH/DoT resolvers");
        LONG_OPTIONS.put("dont-use-trial", "use regular ports instead of trial ports");
        LONG_OPTIONS.put("version", "show program version and exit");
        LONG_OPTIONS.put("proxy", "sets base proxy to use for all dial-outs");
        LONG_OPTIONS.put("cafile", "use custom CA certificate bundle file");
        LONG_OPTIONS.put("user-agent", "value of User-Agent header");
        LONG_OPTIONS.put("hide-SNI", "hide SNI in TLS sessions with proxy server (default: true)");
        LONG_OPTIONS.put("unproxied-version-check", "skip upstream proxy for version checks only");  // NEW
        LONG_OPTIONS.put("help", "show this help message");
    }

    public static void printHelp() {
        System.out.println("Usage: java -jar jhola-proxy.jar [OPTIONS]");
        System.out.println();
        System.out.println("Options:");
        for (Map.Entry<String, String> entry : LONG_OPTIONS.entrySet()) {
            System.out.printf("  --%-20s %s%n", entry.getKey(), entry.getValue());
        }
    }

    public static CLIArgs parse(String[] args) {
        CLIArgs cliArgs = new CLIArgs();

        for (int i = 0; i < args.length; i++) {
            String arg = args[i];

            if (arg.equals("--help") || arg.equals("-h")) {
                cliArgs.showHelp = true;
                printHelp();
                continue;
            }

            if (arg.equals("--version")) {
                cliArgs.showVersion = true;
                continue;
            }

            if (!arg.startsWith("--")) {
                continue;
            }

            String option = arg.substring(2);
            String value = null;

            // Handle options that don't take values
            switch (option) {
                case "list-countries":
                    cliArgs.listCountries = true;
                    continue;
                case "list-proxies":
                    cliArgs.listProxies = true;
                    continue;
                case "dont-use-trial":
                    cliArgs.useTrial = false;
                    continue;
                case "version":
                    cliArgs.showVersion = true;
                    continue;
                case "no-proxy-version-check":  // NEW FLAG
                    cliArgs.unproxiedVersionCheck = true;
                    continue;
                case "help":
                    cliArgs.showHelp = true;
                    printHelp();
                    continue;
                default:
                    break;
            }

            // Options that take values
            if (i + 1 < args.length && !args[i + 1].startsWith("--")) {
                value = args[++i];
            }

            if (value == null) {
                System.err.println("Option --" + option + " requires a value");
                printHelp();
                System.exit(2);
            }

            switch (option) {
                case "ext-ver":
                    cliArgs.extVer = value;
                    break;
                case "force-port-field":
                    cliArgs.forcePortField = value;
                    break;
                case "country":
                    cliArgs.country = value;
                    break;
                case "limit":
                    try {
                        cliArgs.limit = Integer.parseInt(value);
                    } catch (NumberFormatException e) {
                        System.err.println("Invalid limit value: " + value);
                        System.exit(2);
                    }
                    break;
                case "bind-address":
                    cliArgs.bindAddress = value;
                    break;
                case "verbosity":
                    try {
                        cliArgs.verbosity = Integer.parseInt(value);
                    } catch (NumberFormatException e) {
                        System.err.println("Invalid verbosity value: " + value);
                        System.exit(2);
                    }
                    break;
                case "timeout":
                    cliArgs.timeout = parseDuration(value);
                    break;
                case "rotate":
                    cliArgs.rotate = parseDuration(value);
                    break;
                case "backoff-initial":
                    cliArgs.backoffInitial = parseDuration(value);
                    break;
                case "backoff-deadline":
                    cliArgs.backoffDeadline = parseDuration(value);
                    break;
                case "init-retries":
                    try {
                        cliArgs.initRetries = Integer.parseInt(value);
                    } catch (NumberFormatException e) {
                        System.err.println("Invalid init-retries value: " + value);
                        System.exit(2);
                    }
                    break;
                case "init-retry-interval":
                    cliArgs.initRetryInterval = parseDuration(value);
                    break;
                case "proxy-type":
                    cliArgs.proxyType = value;
                    break;
                case "resolver":
                    cliArgs.resolver = Arrays.asList(value.split(","));
                    break;
                case "proxy":
                    cliArgs.upstreamProxy = value;
                    break;
                case "cafile":
                    cliArgs.caFile = value;
                    break;
                case "user-agent":
                    cliArgs.userAgent = value;
                    break;
                case "hide-SNI":
                    cliArgs.hideSNI = Boolean.parseBoolean(value);
                    break;
                default:
                    System.err.println("Unknown option: --" + option);
                    printHelp();
                    System.exit(2);
            }
        }

        // Validation
        if (cliArgs.country == null || cliArgs.country.isEmpty()) {
            System.err.println("Country can't be empty string.");
            System.exit(2);
        }
        if (cliArgs.proxyType == null || cliArgs.proxyType.isEmpty()) {
            System.err.println("Proxy type can't be an empty string.");
            System.exit(2);
        }
        if (cliArgs.listCountries && cliArgs.listProxies) {
            System.err.println("list-countries and list-proxies flags are mutually exclusive");
            System.exit(2);
        }

        return cliArgs;
    }

    private static Duration parseDuration(String value) {
        // Parse Go-style duration strings like "35s", "48h", "3m"
        if (value.endsWith("s")) {
            return Duration.ofSeconds(Long.parseLong(value.substring(0, value.length() - 1)));
        } else if (value.endsWith("m")) {
            return Duration.ofMinutes(Long.parseLong(value.substring(0, value.length() - 1)));
        } else if (value.endsWith("h")) {
            return Duration.ofHours(Long.parseLong(value.substring(0, value.length() - 1)));
        } else if (value.endsWith("ms")) {
            return Duration.ofMillis(Long.parseLong(value.substring(0, value.length() - 2)));
        } else {
            // Assume seconds if no unit
            return Duration.ofSeconds(Long.parseLong(value));
        }
    }
}