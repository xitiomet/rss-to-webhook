@echo off
rem Compiles and runs org.openstatic.RSStoWebhookMain via Maven; arguments are passed to the program.
rem Arguments are passed as one exec.args string, so they must not contain double quotes.
call mvn -q -f "%~dp0pom.xml" compile exec:java -Dexec.mainClass=org.openstatic.RSStoWebhookMain -Dexec.args="%*"
exit /b %ERRORLEVEL%
