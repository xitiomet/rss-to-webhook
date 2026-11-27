package org.openstatic;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;

import org.apache.commons.cli.CommandLine;
import org.apache.commons.cli.DefaultParser;
import org.apache.commons.cli.HelpFormatter;
import org.apache.commons.cli.Option;
import org.apache.commons.cli.Options;
import org.apache.commons.cli.ParseException;
import org.eclipse.jetty.ee10.servlet.ServletContextHandler;
import org.eclipse.jetty.ee10.servlet.ServletHolder;
import org.eclipse.jetty.server.ForwardedRequestCustomizer;
import org.eclipse.jetty.server.HttpConfiguration;
import org.eclipse.jetty.server.HttpConnectionFactory;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;

public class RSStoWebhookMain
{
    record Arguments(int port, Path configFile, String password, String bindAddress, boolean help) {}

    static final int DEFAULT_PORT = 28215;
    static final String DEFAULT_CONFIG_NAME = ".rss-to-webhook.json";

    // The state and log files live beside the config, so the whole directory must be writable.
    static Path defaultConfigFile(Path launchDirectory, Path homeDirectory)
    {
        return (writable(launchDirectory) ? launchDirectory : homeDirectory).resolve(DEFAULT_CONFIG_NAME);
    }

    private static boolean writable(Path directory)
    {
        try
        {
            Files.deleteIfExists(Files.createTempFile(directory, ".rss-to-webhook", ".probe"));
            return true;
        }
        catch (IOException | RuntimeException e)
        {
            return false;
        }
    }

    private static Path defaultConfigFile()
    {
        return defaultConfigFile(Path.of("").toAbsolutePath(), Path.of(System.getProperty("user.home")));
    }

    static Options options()
    {
        Options options = new Options();
        options.addOption(new Option("?", "help", false, "Shows help"));
        options.addOption(new Option("p", "port", true, "HTTP server port (default: " + DEFAULT_PORT + ")"));
        options.addOption(new Option("f", "config-file", true, "Configuration file (default: ./" + DEFAULT_CONFIG_NAME
            + ", or ~/" + DEFAULT_CONFIG_NAME + " if the current directory is not writable)"));
        options.addOption(new Option(null, "password", true, "Password for the admin sign-in page"));
        options.addOption(new Option(null, "bind-address", true, "Listen address (default: 127.0.0.1; remote access requires a password)"));
        return options;
    }

    static Arguments parseArguments(String[] args) throws ParseException
    {
        CommandLine cmd = new DefaultParser().parse(options(), args);
        if (!cmd.getArgList().isEmpty())
            throw new ParseException("Unexpected positional arguments: " + cmd.getArgList());
        if (cmd.hasOption("help"))
            return new Arguments(DEFAULT_PORT, null, null, "127.0.0.1", true);
        int port;
        try
        {
            port = Integer.parseInt(cmd.getOptionValue("port", Integer.toString(DEFAULT_PORT)));
        }
        catch (NumberFormatException e)
        {
            throw new ParseException("Port must be an integer between 1 and 65535");
        }
        if (port < 1 || port > 65535)
            throw new ParseException("Port must be between 1 and 65535");
        String password = cmd.getOptionValue("password");
        if (password != null && password.isEmpty())
            throw new ParseException("Password cannot be empty");
        return new Arguments(port, cmd.hasOption("config-file") ? Path.of(cmd.getOptionValue("config-file")) : defaultConfigFile(),
            password, cmd.getOptionValue("bind-address", "127.0.0.1"), false);
    }

    public static void main(String[] args)
    {
        Arguments arguments;
        try
        {
            arguments = parseArguments(args);
        }
        catch (ParseException | IllegalArgumentException e)
        {
            System.err.println(e.getMessage());
            showHelp(options());
            System.exit(2);
            return;
        }
        if (arguments.help())
        {
            showHelp(options());
            return;
        }
        try
        {
            InetAddress address = InetAddress.getByName(arguments.bindAddress());
            if (!address.isLoopbackAddress() && arguments.password() == null)
                throw new IllegalArgumentException("A password is required when listening outside localhost");
            ConfigStore configs = new ConfigStore(arguments.configFile());
            try (FeedPoller poller = new FeedPoller(configs))
            {
                Server server = createServer(address.getHostAddress(), arguments.port(), configs, poller, arguments.password());
                Thread shutdown = new Thread(() -> stop(server, poller), "rss-to-webhook-shutdown");
                Runtime.getRuntime().addShutdownHook(shutdown);
                try
                {
                    server.start();
                    poller.start();
                    System.out.println("RSS to Webhook admin: http://" + arguments.bindAddress() + ":" + arguments.port() + "/");
                    System.out.println("Configuration: " + arguments.configFile().toAbsolutePath());
                    if (arguments.password() == null)
                        System.out.println("Local admin access is not password protected; use --password to protect it.");
                    server.join();
                }
                finally
                {
                    server.stop();
                    try
                    {
                        Runtime.getRuntime().removeShutdownHook(shutdown);
                    }
                    catch (IllegalStateException e)
                    {
                        // The JVM is shutting down; its hook owns cleanup.
                    }
                }
            }
        }
        catch (Exception e)
        {
            System.err.println("Unable to run RSS to Webhook: " + e.getMessage());
            e.printStackTrace(System.err);
            System.exit(1);
        }
    }

    static Server createServer(String host, int port, ConfigStore configs, FeedPoller poller, String password)
    {
        Server server = new Server();
        HttpConfiguration http = new HttpConfiguration();
        http.addCustomizer(new ForwardedRequestCustomizer());
        ServerConnector connector = new ServerConnector(server, new HttpConnectionFactory(http));
        connector.setHost(host);
        connector.setPort(port);
        server.addConnector(connector);
        ServletContextHandler context = new ServletContextHandler();
        context.setContextPath("/");
        context.addServlet(new ServletHolder(new AdminServlet(configs, poller, password)), "/*");
        server.setHandler(context);
        return server;
    }

    private static synchronized void stop(Server server, FeedPoller poller)
    {
        try
        {
            server.stop();
        }
        catch (Exception e)
        {
            System.err.println("HTTP server shutdown failed: " + e.getMessage());
        }
        try
        {
            poller.close();
        }
        catch (Exception e)
        {
            System.err.println("Poller shutdown failed: " + e.getMessage());
        }
    }

    public static void showHelp(Options options)
    {
        new HelpFormatter().printHelp("rss-to-webhook", "RSS feeds to JSON webhooks with a Jetty admin interface", options, "");
    }
}
