namespace AlexaAlarmSkip.Desktop;

/// <summary>
/// Application entry point for the WebView2 desktop host.
/// </summary>
internal static class Program
{
    [STAThread]
    private static void Main()
    {
        _ = NativeMethods.SetCurrentProcessExplicitAppUserModelID(DesktopConstants.AppUserModelId);

        using var guard = new SingleInstanceGuard();
        if (!guard.TryAcquireOrNotifyExisting())
        {
            return;
        }

        Application.SetUnhandledExceptionMode(UnhandledExceptionMode.CatchException);
        Application.ThreadException += (_, e) =>
        {
            AppLogger.Error("Program", "UI スレッドで未処理例外が発生しました。", e.Exception);
        };
        AppDomain.CurrentDomain.UnhandledException += (_, e) =>
        {
            AppLogger.Error(
                "Program",
                $"AppDomain で未処理例外が発生しました (IsTerminating={e.IsTerminating})。",
                e.ExceptionObject as Exception);
        };

        ApplicationConfiguration.Initialize();
        Application.SetColorMode(SystemColorMode.Dark);

        using var form = new MainForm(guard.Release);
        guard.StartActivationListener(() => form.BringToFrontFromActivation());
        Application.Run(form);
    }
}
