using SonicOrca.Core;
using System;
using System.IO;
using System.Linq;
using System.Reflection;
using System.Text.Json;

namespace S2HD
{
    /// <summary>
    /// Serialised autosave contents. Written as human-readable JSON so the
    /// file can be inspected (and deleted) from a file manager or adb.
    /// </summary>
    public sealed class SaveData
    {
        public int Version { get; set; } = 1;
        public string LevelMnemonic { get; set; } = "ehz";
        public string LevelName { get; set; } = "Emerald Hill Zone";
        public int LevelNumber { get; set; } = 1;
        public int Act { get; set; } = 1;
        public string Protagonist { get; set; } = nameof(CharacterType.Sonic);
        public string Sidekick { get; set; } = nameof(CharacterType.Tails);
        public int Lives { get; set; } = 3;
        public int Rings { get; set; }
        public int Score { get; set; }
        public long SavedAtUnix { get; set; }
    }

    /// <summary>
    /// Reads and writes the autosave file. On Android the file lives directly
    /// in Context.getFilesDir() (exported by the native host as
    /// S2HD_FILES_DIR); on desktop it lives next to the other user data.
    /// </summary>
    public static class SaveManager
    {
        public const string FileName = "autosave.json";

        private static readonly object Sync = new object();
        private static readonly JsonSerializerOptions JsonOptions = new JsonSerializerOptions
        {
            WriteIndented = true
        };

        private static Level _activeLevel;

        static SaveManager()
        {
            // Persist when Android sends the app to the background (home
            // button, task switch, screen lock) so progress is never lost.
            try
            {
                SonicOrca.SDL2.SDL2WindowContext.Backgrounded += OnBackgrounded;
            }
            catch
            {
                // SDL2 window context may not be initialised on every host.
            }
        }

        /// <summary>Level currently being played, used by the background hook.</summary>
        public static Level ActiveLevel
        {
            get { lock (Sync) { return _activeLevel; } }
            set { lock (Sync) { _activeLevel = value; } }
        }

        private static void OnBackgrounded()
        {
            Level level = ActiveLevel;
            if (level != null)
                SaveLevel(level);
        }

        public static string SaveDirectory
        {
            get
            {
                string filesDir = Environment.GetEnvironmentVariable("S2HD_FILES_DIR");
                if (!string.IsNullOrEmpty(filesDir))
                    return filesDir;

                if (OperatingSystem.IsAndroid())
                {
                    // Managed assemblies live in <filesDir>/managed; if the
                    // native host did not export the folder, derive it.
                    string entryDir = Path.GetDirectoryName(Assembly.GetEntryAssembly()?.Location ?? string.Empty);
                    if (!string.IsNullOrEmpty(entryDir))
                    {
                        DirectoryInfo parent = Directory.GetParent(entryDir);
                        if (parent != null)
                            return parent.FullName;
                    }
                }
                return Program.UserDataDirectory;
            }
        }

        public static string SavePath => Path.Combine(SaveDirectory, FileName);

        public static bool HasSave
        {
            get
            {
                try { return File.Exists(SavePath); }
                catch { return false; }
            }
        }

        public static SaveData Load()
        {
            lock (Sync)
            {
                try
                {
                    if (!File.Exists(SavePath))
                        return null;
                    SaveData data = JsonSerializer.Deserialize<SaveData>(File.ReadAllText(SavePath), JsonOptions);
                    if (data == null)
                        return null;
                    return Normalise(data);
                }
                catch (Exception ex)
                {
                    System.Diagnostics.Trace.WriteLine("Could not read autosave: " + ex.Message);
                    return null;
                }
            }
        }

        public static void Delete()
        {
            lock (Sync)
            {
                try
                {
                    if (File.Exists(SavePath))
                        File.Delete(SavePath);
                }
                catch (Exception ex)
                {
                    System.Diagnostics.Trace.WriteLine("Could not delete autosave: " + ex.Message);
                }
            }
        }

        /// <summary>
        /// Snapshot the current level/act, character, lives, rings and score.
        /// Only called while the level is in the Playing state (paused still
        /// counts) so a death animation can never overwrite a good save.
        /// </summary>
        public static void SaveLevel(Level level)
        {
            if (level == null || level.Player == null || level.PrepareSettings == null)
                return;
            if (level.State != LevelState.Playing)
                return;

            string mnemonic = GetMnemonic(level.PrepareSettings.AreaResourceKey);
            if (string.IsNullOrEmpty(mnemonic))
                return;

            LevelInfo info = Levels.LevelList.FirstOrDefault(x =>
                x.Mnemonic.Equals(mnemonic, StringComparison.OrdinalIgnoreCase));

            int act = level.CurrentAct > 0 ? level.CurrentAct : level.PrepareSettings.Act;
            if (act < 1)
                act = 1;

            SaveData data = new SaveData
            {
                Version = 1,
                LevelMnemonic = mnemonic,
                LevelName = info != null ? info.Name : mnemonic.ToUpperInvariant(),
                LevelNumber = level.PrepareSettings.LevelNumber > 0 ? level.PrepareSettings.LevelNumber : 1,
                Act = act,
                Protagonist = level.Player.ProtagonistCharacterType.ToString(),
                Sidekick = level.Player.SidekickCharacterType.ToString(),
                Lives = Math.Max(0, level.Player.Lives),
                Rings = Math.Clamp(level.Player.CurrentRings, 0, 999),
                Score = Math.Max(0, level.Player.Score),
                SavedAtUnix = DateTimeOffset.UtcNow.ToUnixTimeSeconds()
            };

            Write(data);
        }

        private static void Write(SaveData data)
        {
            lock (Sync)
            {
                try
                {
                    Directory.CreateDirectory(SaveDirectory);
                    string json = JsonSerializer.Serialize(data, JsonOptions);
                    string tempPath = SavePath + ".tmp";
                    File.WriteAllText(tempPath, json);
                    File.Move(tempPath, SavePath, true);
                }
                catch (Exception ex)
                {
                    System.Diagnostics.Trace.WriteLine("Could not write autosave: " + ex.Message);
                }
            }
        }

        public static LevelPrepareSettings CreatePrepareSettings(SaveData data)
        {
            data = Normalise(data);
            string areaKey = Levels.GetAreaResourceKey(data.LevelMnemonic)
                             ?? Levels.GetAreaResourceKey("ehz");
            return new LevelPrepareSettings
            {
                AreaResourceKey = areaKey,
                Act = data.Act,
                LevelNumber = data.LevelNumber,
                Lives = data.Lives,
                Score = data.Score,
                Rings = data.Rings,
                ProtagonistCharacter = ParseCharacter(data.Protagonist, CharacterType.Sonic),
                SidekickCharacter = ParseCharacter(data.Sidekick, CharacterType.Null)
            };
        }

        /// <summary>Short description shown under CONTINUE on the title menu.</summary>
        public static string Describe(SaveData data)
        {
            if (data == null)
                return string.Empty;
            data = Normalise(data);
            return string.Format(
                "{0} - ACT {1}  |  {2}  |  LIVES {3}  RINGS {4}  SCORE {5}",
                data.LevelName.ToUpperInvariant(), data.Act,
                DescribeCharacter(ParseCharacter(data.Protagonist, CharacterType.Sonic),
                                  ParseCharacter(data.Sidekick, CharacterType.Null)),
                data.Lives, data.Rings, data.Score);
        }

        private static string DescribeCharacter(CharacterType protagonist, CharacterType sidekick)
        {
            if (protagonist == CharacterType.Sonic && sidekick == CharacterType.Tails)
                return "SONIC & TAILS";
            if (protagonist == CharacterType.Sonic)
                return "SONIC";
            if (protagonist == CharacterType.Tails)
                return "TAILS";
            if (protagonist == CharacterType.Knuckles)
                return "KNUCKLES";
            return "SONIC";
        }

        private static CharacterType ParseCharacter(string value, CharacterType fallback)
        {
            CharacterType result;
            if (!string.IsNullOrEmpty(value) &&
                Enum.TryParse(value, true, out result) &&
                result != CharacterType.Null)
                return result;
            return fallback;
        }

        private static string GetMnemonic(string areaResourceKey)
        {
            if (string.IsNullOrEmpty(areaResourceKey))
                return null;
            foreach (LevelInfo info in Levels.LevelList)
            {
                if (string.Equals(Levels.GetAreaResourceKey(info.Mnemonic), areaResourceKey,
                                  StringComparison.OrdinalIgnoreCase))
                    return info.Mnemonic;
            }
            // Fallback: .../LEVELS/EHZ/AREA
            string[] parts = areaResourceKey.Split('/');
            for (int i = 0; i < parts.Length - 1; i++)
            {
                if (parts[i].Equals("LEVELS", StringComparison.OrdinalIgnoreCase))
                    return parts[i + 1].ToLowerInvariant();
            }
            return null;
        }

        private static SaveData Normalise(SaveData data)
        {
            if (data == null)
                return null;
            if (string.IsNullOrEmpty(data.LevelMnemonic))
                data.LevelMnemonic = "ehz";
            if (string.IsNullOrEmpty(data.LevelName))
                data.LevelName = data.LevelMnemonic.ToUpperInvariant();
            if (data.LevelNumber < 1)
                data.LevelNumber = 1;
            if (data.Act < 1)
                data.Act = 1;
            if (data.Lives < 0)
                data.Lives = 0;
            data.Rings = Math.Clamp(data.Rings, 0, 999);
            if (data.Score < 0)
                data.Score = 0;
            if (string.IsNullOrEmpty(data.Protagonist))
                data.Protagonist = nameof(CharacterType.Sonic);
            if (string.IsNullOrEmpty(data.Sidekick))
                data.Sidekick = nameof(CharacterType.Null);
            return data;
        }
    }
}
