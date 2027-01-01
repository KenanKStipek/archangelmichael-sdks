using System.Globalization;
using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;

namespace ArchangelMichael;

/// <summary>
/// JSON as we need it. .NET writes an emoji as <c>\ud83d\ude00</c>, and can't read half of one: so strings are ours.
/// </summary>
internal static partial class Json
{
    /// <summary>null if it can't be read, and not the reader's error, which can quote the text.</summary>
    internal static JsonDocument? Read(string text)
    {
        try
        {
            return JsonDocument.Parse(Valid(text), new JsonDocumentOptions { MaxDepth = int.MaxValue });
        }
        catch (JsonException)
        {
            return null;
        }
    }

    internal static bool IsJson(string text)
    {
        using var read = Read(text);
        return read is not null;
    }

    /// <summary><see cref="Read(string)"/> for bytes, which have to be UTF-8.</summary>
    internal static JsonDocument? Read(byte[] utf8)
    {
        try
        {
            return Read(new UTF8Encoding(false, throwOnInvalidBytes: true).GetString(utf8));
        }
        catch (DecoderFallbackException)
        {
            return null;
        }
    }

    /// <summary>The characters of a string that stands in JSON.</summary>
    internal static string TextOf(JsonElement text) =>
        text.ValueKind == JsonValueKind.String ? Unquoted(text.GetRawText()) : throw new FormatException();

    internal static string Unquoted(string written) => Escape().Replace(written[1..^1], e =>
        e.Value[1] == 'u'
            ? ((char)int.Parse(e.ValueSpan[2..], NumberStyles.HexNumber, CultureInfo.InvariantCulture)).ToString()
            : e.Value[1] switch { 'n' => "\n", 'r' => "\r", 't' => "\t", 'b' => "\b", 'f' => "\f", var c => $"{c}" });

    internal static string Quoted(string text) => '"' + ToEscape().Replace(text, c => c.Value switch
    {
        "\"" or "\\" => '\\' + c.Value,
        "\n" => "\\n",
        "\r" => "\\r",
        "\t" => "\\t",
        _ => $"\\u{(int)c.Value[0]:x4}",
    }) + '"';

    /// <summary>Half a character, as a cut emoji leaves one, becomes U+FFFD: it can't be sent.</summary>
    internal static string Valid(string text) => Encoding.UTF8.GetString(Encoding.UTF8.GetBytes(text));

    [GeneratedRegex(@"\\(?:u[0-9A-Fa-f]{4}|.)")]
    private static partial Regex Escape();

    [GeneratedRegex(@"[\x00-\x1f""\\]")]
    private static partial Regex ToEscape();
}
