// Decompiled with JetBrains decompiler
// Type: S2HD.Program
// Assembly: S2HD, Version=2.0.1012.10521, Culture=neutral, PublicKeyToken=null
// MVID: 18631A0F-16CF-4E18-8563-1EC5E54750D6
// Assembly location: C:\Games\S2HD_2.0.1012-rc2\S2HD.exe

using SonicOrca;
using SonicOrca.SDL2;
using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Threading;

namespace S2HD
{

    public static class Program
    {
      // --- Android diagnostics ------------------------------------------------
      // Managed output is forwarded to logcat (tag S2HD), and unrecoverable
      // errors are shown by the native host as a dialog instead of vanishing.
      private const int AndroidLogInfo = 4;
      private const int AndroidLogError = 6;

      [DllImport("log", EntryPoint = "__android_log_print")]
      private static extern int AndroidLogPrint(int priority, string tag, string format, string message);

      [DllImport("libmain.so", EntryPoint = "s2hd_show_fatal_message")]
      private static extern void ShowFatalMessageNative(string title, string message);

      private static void AndroidLog(int priority, string message)
      {
        if (!OperatingSystem.IsAndroid() || string.IsNullOrEmpty(message))
          return;
        try { AndroidLogPrint(priority, "S2HD", "%s", message); }
        catch { }
      }

      private sealed class AndroidTraceListener : TraceListener
      {
        public override void Write(string message) => Program.AndroidLog(Program.AndroidLogInfo, message);
        public override void WriteLine(string message) => Program.AndroidLog(Program.AndroidLogInfo, message);
      }

      public const string BuildConfigurationName = "RELEASE";
      public static Version AppVersion = Assembly.GetExecutingAssembly().GetName().Version;
      public static string AppArchitecture = Environment.Is64BitProcess ? "x64" : "x86";
      public static Version AppMinOpenGLVersion = new Version(3, 3);
      private static string IniConfigurationPath = "sonicorca.cfg";

      public static IniConfiguration Configuration { get; private set; }

      public static string UserDataDirectory
      {
        get
        {
          string fromEnv = Environment.GetEnvironmentVariable("S2HD_USERDATA_DIR");
          if (!string.IsNullOrEmpty(fromEnv))
            return fromEnv;
          if (OperatingSystem.IsAndroid())
          {
            // Internal storage next to the managed assemblies (files/managed ->
            // files/S2HD-user) is always writable for the app. No absolute
            // device paths are assumed: everything is derived from the entry
            // assembly location (or the S2HD_DATA_DIR env set by the native host).
            string entryDir = Path.GetDirectoryName(Assembly.GetEntryAssembly()?.Location ?? string.Empty);
            if (!string.IsNullOrEmpty(entryDir))
              return Path.GetFullPath(Path.Combine(entryDir, "..", "S2HD-user"));
            string dataDir = Environment.GetEnvironmentVariable("S2HD_DATA_DIR");
            if (!string.IsNullOrEmpty(dataDir))
              return Path.GetFullPath(Path.Combine(dataDir, "..", "S2HD-user"));
            return Path.Combine(AppContext.BaseDirectory, "S2HD-user");
          }
          return Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.Personal), "SonicOrca");
        }
      }

      /// <summary>
      /// Candidate roots that may contain the original game files
      /// (a &lt;root&gt;/data directory with *.dat resource files, an optional
      /// &lt;root&gt;/mods directory and a &lt;root&gt;/shaders directory).
      /// On Android the read-only APK directory is never used for these files.
      /// The native host (libmain.so) exports S2HD_DATA_DIR pointing at the
      /// app external-files "S2HD" folder (created by MainActivity), where the
      /// user places a copy of the original S2HD release folder. Entry-assembly
      /// relative candidates (internal files/S2HD) work without any absolute
      /// device path.
      /// </summary>
      public static IReadOnlyList<string> GetDataRootCandidates()
      {
        List<string> candidates = new List<string>();
        string fromEnv = Environment.GetEnvironmentVariable("S2HD_DATA_DIR");
        if (!string.IsNullOrEmpty(fromEnv))
        {
          candidates.Add(fromEnv);
          candidates.Add(Path.Combine(fromEnv, ".."));
        }
        if (OperatingSystem.IsAndroid())
        {
          // getExternalFilesDir(null)/S2HD as prepared by MainActivity; the
          // native host normally exports it as S2HD_DATA_DIR already.
          candidates.Add("/storage/emulated/0/Android/data/com.sonicorca.s2hd/files/S2HD");
        }
        string entryDir = Path.GetDirectoryName(Assembly.GetEntryAssembly()?.Location ?? string.Empty);
        if (!string.IsNullOrEmpty(entryDir))
        {
          candidates.Add(entryDir);
          candidates.Add(Path.Combine(entryDir, "..", "S2HD"));
          candidates.Add(Path.Combine(entryDir, ".."));
        }
        candidates.Add(AppContext.BaseDirectory);
        candidates.Add(Directory.GetCurrentDirectory());
        return candidates.Where(IsUsableDataRoot).Distinct().ToList();
      }

      /// <summary>
      /// A data root must be a real directory below a filesystem root. On
      /// Android the process current directory is "/", so without this filter
      /// Path.Combine("/", "data") probes the system "/data" directory and
      /// fails with "Access to the path '/data' is denied".
      /// </summary>
      private static bool IsUsableDataRoot(string path)
      {
        if (string.IsNullOrWhiteSpace(path))
          return false;
        string full;
        try { full = Path.GetFullPath(path); }
        catch { return false; }
        string root = Path.GetPathRoot(full);
        if (!string.IsNullOrEmpty(root) &&
            string.Equals(Path.TrimEndingDirectorySeparator(full),
                          Path.TrimEndingDirectorySeparator(root),
                          StringComparison.Ordinal))
          return false;
        return true;
      }

      /// <summary>
      /// Safe directory probe: unreadable folders (e.g. Android's /data) are
      /// treated as empty instead of throwing UnauthorizedAccessException.
      /// </summary>
      public static bool TryGetDatFiles(string directory, out string[] files)
      {
        files = Array.Empty<string>();
        if (string.IsNullOrEmpty(directory) || !IsUsableDataRoot(directory))
          return false;
        try
        {
          if (!Directory.Exists(directory))
            return false;
          files = Directory.GetFiles(directory, "*.dat");
          return files.Length > 0;
        }
        catch (Exception ex) when (ex is UnauthorizedAccessException || ex is IOException)
        {
          Trace.WriteLine($"Skipping unreadable data folder {directory}: {ex.Message}");
          return false;
        }
      }

      private static string LogPath => Path.Combine(Program.UserDataDirectory, "sonicorca.log");

      public static IReadOnlyList<string> CommandLineArguments { get; private set; }

      private static void Main(string[] args)
      {
        try
        {
          Program.CommandLineArguments = (IReadOnlyList<string>) args;
          Program.EnsureUserDataDirectoryExists();
          Program.WriteLogHeader();
          Program.LoadConfiguration();
          Program.RunOrFocusGame();
        }
        catch (Exception ex)
        {
          // Never let the process disappear without an explanation: log the
          // full exception and ask the native host to show a dialog.
          try { Program.LogException(ex); } catch { }
          Program.ShowErrorMessageBox(ex.Message);
        }
      }

      /// <summary>
      /// Returns the first root that contains the original game files
      /// (data/*.dat and shaders/*.shader) or throws an explanatory
      /// exception listing the folders that were searched.
      /// </summary>
      public static string RequireGameResources()
      {
        List<string> searched = new List<string>();
        foreach (string root in Program.GetDataRootCandidates())
        {
          if (string.IsNullOrEmpty(root))
            continue;
          searched.Add(root);
          string dataDir = Path.Combine(root, "data");
          bool hasData = Program.TryGetDatFiles(dataDir, out _) ||
                         Program.TryGetDatFiles(root, out _);
          string shadersDir = Path.Combine(root, "shaders");
          bool hasShaders;
          try
          {
            hasShaders = Directory.Exists(shadersDir) &&
                         Directory.GetFiles(shadersDir, "*.shader", SearchOption.AllDirectories).Length > 0;
          }
          catch (Exception ex) when (ex is UnauthorizedAccessException || ex is IOException)
          {
            hasShaders = false;
          }
          if (hasData && hasShaders)
            return root;
        }
        string primary = Program.GetDataRootCandidates().FirstOrDefault(x => !string.IsNullOrEmpty(x)) ?? "<unknown>";
        throw new InvalidOperationException(
          "Game files not found.\n\n" +
          "Copy the original Sonic 2 HD files into:\n" + primary + "\n\n" +
          "Expected there:\n  data/*.dat\n  shaders/*.shader\n\n" +
          "Searched folders:\n  " + string.Join("\n  ", searched.Distinct()) + "\n\n" +
          "On Android this folder is:\n" +
          "  /storage/emulated/0/Android/data/com.sonicorca.s2hd/files/S2HD/\n" +
          "(data/ and shaders/ from the PC version, e.g. via a file manager or adb push).");
      }

      private static void EnsureUserDataDirectoryExists()
      {
        if (Directory.Exists(Program.UserDataDirectory))
          return;
        Directory.CreateDirectory(Program.UserDataDirectory);
      }

      private static void LoadConfiguration()
      {
        string path = Path.Combine(Program.UserDataDirectory, Program.IniConfigurationPath);
        if (File.Exists(path))
        {
          Program.Configuration = new IniConfiguration(path);
        }
        else
        {
          Program.Configuration = new IniConfiguration();
          Program.Configuration.SetProperty("video", "fullscreen", "0");
          Program.Configuration.SetProperty("audio", "volume", "1.0");
          Program.Configuration.SetProperty("audio", "music_volume", "0.5");
          Program.Configuration.SetProperty("audio", "sound_volume", "1.0");
          Program.Configuration.Save(path);
        }
      }

      private static void RunOrFocusGame()
      {
        // Named mutexes are not supported on Android/Unix runtimes; a single
        // instance is guaranteed by the Android activity model there.
        if (OperatingSystem.IsAndroid() || !OperatingSystem.IsWindows())
        {
          Program.RunGame();
          return;
        }
        bool createdNew;
        using (new Mutex(true, "SonicOrca", out createdNew))
        {
          if (createdNew || Program.Configuration.GetPropertyBoolean("debug", "allow_multiple_instances"))
            Program.RunGame();
          else
            Program.FocusGame();
        }
      }

      private static IPlatform GetPlatform() => (IPlatform) SDL2Platform.Instance;

      private static void RunGame()
      {
        using (IPlatform platform = Program.GetPlatform())
        {
          try
          {
            platform.Initialise();
          }
          catch (Exception ex)
          {
            Program.LogException(ex);
            Program.ShowErrorMessageBox(ex.Message);
            return;
          }
          if (!Program.CheckOpenGL(platform))
            return;
          using (S2HDSonicOrcaGameContext sonicOrcaGameContext = new S2HDSonicOrcaGameContext(platform))
          {
            try
            {
              Trace.WriteLine("Initialising game");
              Trace.Indent();
              sonicOrcaGameContext.Initialise();
              Trace.Unindent();
              Trace.WriteLine("Running game");
              Trace.Indent();
              sonicOrcaGameContext.Run();
            }
            catch (Exception ex)
            {
              if (Debugger.IsAttached)
                throw;
              Program.LogException(ex);
              Program.ShowErrorMessageBox(ex.Message);
            }
            finally
            {
              Trace.Unindent();
            }
          }
        }
        Trace.Unindent();
        Trace.WriteLine(new string('-', 80 /*0x50*/));
        Trace.WriteLine(string.Empty);
      }

      private static void FocusGame()
      {
        Process current = Process.GetCurrentProcess();
        Process process = ((IEnumerable<Process>) Process.GetProcessesByName(current.ProcessName)).Where<Process>((Func<Process, bool>) (x => x.Id != current.Id)).FirstOrDefault<Process>();
        if (process == null)
          return;
#if WINDOWS_MESSAGE_BOX
        WindowsShell.SetForegroundWindow(process.MainWindowHandle);
#endif
      }

      private static bool CheckOpenGL(IPlatform platform)
      {
        Trace.WriteLine("Verifying OpenGL version");
        Version openGlVersion = platform.GetOpenGLVersion();
        Trace.WriteLine($"OpenGL {openGlVersion.Major}.{openGlVersion.Minor}");
        // OpenGL ES 3.x is the Android equivalent of desktop OpenGL 3.3 for
        // this renderer (ES 3.0+ supports VAOs, MRT framebuffers, instancing-free
        // shader model used here after the GLSL ES conversion in GLShader).
        if (OperatingSystem.IsAndroid())
        {
          if (openGlVersion.Major >= 3)
            return true;
        }
        else if (!(openGlVersion < Program.AppMinOpenGLVersion))
          return true;
        Trace.WriteLine("OpenGL version too low");
        Program.ShowErrorMessageBox($"OpenGL {Program.AppMinOpenGLVersion.Major}.{Program.AppMinOpenGLVersion.Minor} or later is required.");
        return false;
      }

      public static void ShowErrorMessageBox(string text)
      {
        Trace.WriteLine("ERROR: " + text);
        Console.Error.WriteLine(text);
        Program.AndroidLog(Program.AndroidLogError, text);
        if (OperatingSystem.IsAndroid())
        {
          try { Program.ShowFatalMessageNative("Sonic 2 HD", text); }
          catch (Exception ex) { Trace.WriteLine("Could not show the error dialog: " + ex.Message); }
        }
#if WINDOWS_MESSAGE_BOX
        WindowsShell.ShowMessageBox(text, "SonicOrca");
#endif
      }

      private static void WriteLogHeader()
      {
        Trace.AutoFlush = true;
        Trace.Listeners.Add((TraceListener) new TextWriterTraceListener(Program.LogPath));
        Trace.Listeners.Add((TraceListener) new ConsoleTraceListener());
        if (OperatingSystem.IsAndroid())
          Trace.Listeners.Add((TraceListener) new Program.AndroidTraceListener());
        Trace.WriteLine((object) Environment.OSVersion);
        Trace.WriteLine($"SonicOrca {Program.AppVersion} [{"RELEASE"} {Program.AppArchitecture}]");
        Trace.WriteLine(DateTime.Now.ToString("dd MMMM yyyy @ hh:mm tt"));
        Trace.WriteLine(new string('-', 80 /*0x50*/));
        Trace.Indent();
      }

      public static void LogException(Exception ex, bool logStackTrace = true)
      {
        string[] strArray1 = ex.Message.Split(Environment.NewLine.ToCharArray(), StringSplitOptions.RemoveEmptyEntries);
        if (strArray1.Length <= 1)
        {
          Trace.WriteLine("EXCEPTION: " + strArray1[0]);
        }
        else
        {
          Trace.WriteLine("EXCEPTION:");
          Trace.Indent();
          foreach (string message in strArray1)
            Trace.WriteLine(message);
          Trace.Unindent();
        }
        if (ex.InnerException != null)
        {
          Trace.Indent();
          Program.LogException(ex.InnerException);
          Trace.Unindent();
        }
        if (!logStackTrace || string.IsNullOrEmpty(ex.StackTrace))
          return;
        string[] strArray2 = ex.StackTrace.Split(Environment.NewLine.ToCharArray(), StringSplitOptions.RemoveEmptyEntries);
        Trace.WriteLine("STACK TRACE:");
        Trace.Indent();
        foreach (string str in strArray2)
          Trace.WriteLine(str.Trim());
        Trace.Unindent();
      }
    }
}
