package org.openstatic;

import org.apache.commons.cli.*;

public class RSStoWebhookMain
{


    public static void main(String[] args)
    {
        CommandLine cmd = null;
        Options options = new Options();
        CommandLineParser parser = new DefaultParser();
        options.addOption(new Option("?", "help", false, "Shows help"));
        try
        {
            cmd = parser.parse(options, args);

            if (cmd.hasOption("?"))
            {
                showHelp(options);
            }
        } catch (Exception e) {
            e.printStackTrace(System.err);
        }
    }
    public static void showHelp(Options options)
    {
        HelpFormatter formatter = new HelpFormatter();
        formatter.printHelp( "rss-to-webhook", "RSS to Webhook: A Simple way to have RSS feeds create webhooks", options, "" );
        System.exit(0);
    }
}
