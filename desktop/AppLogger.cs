using System.Text;
using System.Text.RegularExpressions;

namespace AlexaAlarmSkip.Desktop;

/// <summary>
/// Thread-safe lightweight file logger with 1 MB rotation and sensitive-data sanitization.
/// </summary>
internal static partial class AppLogger
{
    private static readonly Lock SyncLock = new();
    private static readonly UTF8Encoding Utf8NoBom = new(encoderShouldEmitUTF8Identifier: false);

    public static string LogDirectoryPath => Path.Combine(
        DesktopConstants.AppDataDirectory,
        DesktopConstants.LogDirectoryName);

    public static string LogFilePath => Path.Combine(
        LogDirectoryPath,
        DesktopConstants.LogFileName);

    public static void Info(string source, string message) => Write("INFO", source, message, null);

    public static void Warn(string source, string message) => Write("WARN", source, message, null);

    public static void Error(string source, string message, Exception? ex = null) => Write("ERROR", source, message, ex);

    /// <summary>
    /// Redacts tokens, cookies, CSRF values, and auth headers from log text.
    /// </summary>
    public static string Sanitize(string? text)
    {
        if (string.IsNullOrEmpty(text))
        {
            return string.Empty;
        }

        string sanitized = JsonOrColonSecretRegex().Replace(text, "$1[REDACTED]");
        sanitized = QuerySecretRegex().Replace(sanitized, "$1[REDACTED]");
        sanitized = BearerHeaderRegex().Replace(sanitized, "$1[REDACTED]");
        sanitized = CookieHeaderRegex().Replace(sanitized, "$1[REDACTED]");
        return sanitized;
    }

    private static void Write(string level, string source, string message, Exception? ex)
    {
        try
        {
            string timestamp = DateTimeOffset.Now.ToString("yyyy-MM-ddTHH:mm:ss.fffzzz");
            string body = ex is null ? message : $"{message}{Environment.NewLine}{ex}";
            string sanitizedBody = Sanitize(body);
            string line = $"{timestamp} [{level}] [{source}] {sanitizedBody}{Environment.NewLine}";

            lock (SyncLock)
            {
                string logDir = LogDirectoryPath;
                Directory.CreateDirectory(logDir);

                string logPath = LogFilePath;
                if (File.Exists(logPath))
                {
                    var info = new FileInfo(logPath);
                    if (info.Length >= DesktopConstants.MaxLogFileBytes)
                    {
                        string rotatedPath = Path.Combine(logDir, DesktopConstants.RotatedLogFileName);
                        File.Move(logPath, rotatedPath, overwrite: true);
                    }
                }

                File.AppendAllText(logPath, line, Utf8NoBom);
            }
        }
        catch
        {
            // Never let logging failures crash the application.
        }
    }

    [GeneratedRegex(
        @"([""']?(?:refreshToken|accessToken|localCookie|cookie|csrf|macDms|frc|map-md|x-amzn-alexa-app)[""']?\s*:\s*)(?:""[^""]*""|'[^']*'|[^,\s\}\]]+)",
        RegexOptions.IgnoreCase | RegexOptions.CultureInvariant)]
    private static partial Regex JsonOrColonSecretRegex();

    [GeneratedRegex(
        @"((?:^|[?&;\s])(?:refreshToken|accessToken|localCookie|cookie|csrf|macDms|frc|map-md|x-amzn-alexa-app)=)([^&\s;]+)",
        RegexOptions.IgnoreCase | RegexOptions.CultureInvariant)]
    private static partial Regex QuerySecretRegex();

    [GeneratedRegex(
        @"(\bAuthorization\s*:\s*Bearer\s+)([^\r\n]+)",
        RegexOptions.IgnoreCase | RegexOptions.CultureInvariant)]
    private static partial Regex BearerHeaderRegex();

    [GeneratedRegex(
        @"(\b(?:Cookie|Set-Cookie)\s*:\s*)([^\r\n]+)",
        RegexOptions.IgnoreCase | RegexOptions.CultureInvariant)]
    private static partial Regex CookieHeaderRegex();
}
