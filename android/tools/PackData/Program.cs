using System;
using System.IO;
using SonicOrca.Resources;

namespace SonicOrca.Tools
{
  /// <summary>
  /// Packs loose SonicOrca asset directories into SORF .dat archives with the
  /// engine's own ResourceFile writer (no custom format, no generated art).
  ///
  /// For every subdirectory &lt;dir&gt; of the input directory that contains a
  /// "sonicorca" folder, writes &lt;output&gt;/&lt;dir&gt;.dat exactly like
  /// S2HDSonicOrcaGameContext.CreateDataResourceFiles does.
  /// </summary>
  public static class Program
  {
    public static int Main(string[] args)
    {
      if (args.Length != 2)
      {
        Console.Error.WriteLine("usage: PackData <input-directory> <output-directory>");
        return 2;
      }

      string input = args[0];
      string output = args[1];
      if (!Directory.Exists(input))
      {
        Console.Error.WriteLine($"input directory not found: {input}");
        return 1;
      }
      Directory.CreateDirectory(output);

      int packed = 0;
      foreach (string directory in Directory.GetDirectories(input))
      {
        string source = Path.Combine(directory, "sonicorca");
        if (!Directory.Exists(source))
          continue;

        string target = Path.Combine(output, Path.GetFileName(directory) + ".dat");
        ResourceTree tree = new ResourceTree();
        ResourceFile.GetResourcesFromDirectory(tree, source);
        new ResourceFile(target).Write(tree);
        Console.WriteLine($"packed {source} -> {target}");
        packed++;
      }

      if (packed == 0)
      {
        Console.Error.WriteLine($"no <name>/sonicorca directories found under {input}");
        return 1;
      }
      return 0;
    }
  }
}
