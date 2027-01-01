using System.Runtime.CompilerServices;
using System.Text;
using System.Text.RegularExpressions;

namespace ArchangelMichael;

/// <summary>
/// The value to put in for a name, which stands in a web address or in its query or not; null: leave the name.
/// </summary>
internal delegate string? ValueOf(string name, bool inAddress, bool inQuery);

/// <summary>
/// Puts the values back in one pass: what was put in isn't looked at again. The text may come in parts, cut between words.
/// </summary>
internal sealed partial class Restorer(ValueOf valueOf)
{
    /// <summary>No name is as long as this, with an escape before it and three underscores on each side.</summary>
    private const int Longest = 300;

    // An address begins at http:, https: or a // without a : before it, and ends with the next character up to the space. But
    // if a sign stands right before it, as in <https://…> and "https://…", it goes on to the one that closes it, or to the
    // end of the line. One can stand in another.
    private bool isInPlain; // in one that ends with the next space
    private int awaited; // the signs that others go on to
    private int place; // see PlaceBehind
    private string last = " "; // the three characters before, since `\"//` can come in four pieces

    /// <summary>
    /// The text with the values back in it. In a JSON object or list, also one in a code fence, they are written as JSON.
    /// </summary>
    internal static string PutBack(string text, ValueOf valueOf)
    {
        var json = Fence().Match(text) is { Success: true } fence ? fence.Groups[1].Value : text;
        return json.AsSpan().TrimStart(" \t\r\n") is ['{' or '[', ..] && Json.IsJson(json)
            ? PutBackInStrings(text, valueOf) // no quote stands outside of the JSON
            : PutBackInText(text, valueOf);
    }

    internal static string PutBackInText(string text, ValueOf valueOf) => new Restorer(valueOf).Next(text);

    /// <summary>
    /// Any name of the kinds that these have, such as EMAIL. There are few: a look for each word takes much longer.
    /// </summary>
    internal static Regex NamesLike(IEnumerable<string> names) =>
        new($"(?:{string.Join('|', names.Select(name => name[..name.LastIndexOf('_')]).Distinct())})_[1-9][0-9]*");

    /// <summary>
    /// Only to look into: the text with these values in it, whatever stands around their names. Null: it would be longer
    /// than <paramref name="most"/>.
    /// </summary>
    internal static string? WithValues(string text, Regex names, Dictionary<string, string> values, int most)
    {
        long left = most - text.Length;
        var whole = names.Replace(text, name =>
        {
            if (!values.TryGetValue(name.Value, out var value)) return name.Value;
            left -= value.Length;
            return left < 0 ? name.Value : value;
        });
        return left < 0 ? null : whole;
    }

    /// <summary>The JSON that an AI wrote for a tool, with the values in its strings.</summary>
    internal static string PutBackInJson(string json, ValueOf valueOf)
    {
        if (string.IsNullOrWhiteSpace(json)) return json;
        return Json.IsJson(json)
            ? PutBackInStrings(json, valueOf)
            : throw new ArchangelException("not_json", "The tool's input isn't JSON");
    }

    /// <summary>The same for a text in pieces. A word at the end of a piece waits: it may go on in the next.</summary>
    internal static async IAsyncEnumerable<string> PutBackInStreamAsync(
        IAsyncEnumerable<string> pieces, ValueOf valueOf, [EnumeratorCancellation] CancellationToken cancellationToken)
    {
        var restorer = new Restorer(valueOf);
        var held = "";
        await foreach (var piece in pieces.WithCancellation(cancellationToken).ConfigureAwait(false))
        {
            held += piece;
            var word = held.Length;
            while (word > 0 && (char.IsAsciiLetterOrDigit(held[word - 1]) || held[word - 1] == '_')) word--;
            if (word > 0 && held[word - 1] is '\\' or '%') word--; // or it is an escape
            // A longer word is no name, so its beginning passes as it is.
            var cut = Math.Max(word, held.Length - Longest);
            var certain = restorer.Next(held[..word]) + held[word..cut];
            held = held[cut..];
            if (certain != "") yield return certain;
        }
        if (held != "") yield return restorer.Next(held);
    }

    /// <summary>Each string is a text of its own. Everything else stays as it is written, long numbers too.</summary>
    private static string PutBackInStrings(string json, ValueOf valueOf) => JsonString().Replace(json, written =>
    {
        var text = Json.Unquoted(written.Value);
        var back = PutBackInText(text, valueOf);
        return back == text ? written.Value : Json.Quoted(Json.Valid(back));
    });

    private bool IsInAddress => isInPlain || awaited != 0;

    /// <summary>Whether a + is read as a space here.</summary>
    private bool IsInQuery => place is 2 or 6;

    private string Next(string part)
    {
        var all = last + part;
        var restored = new StringBuilder();
        var done = last.Length;
        for (var at = done; at < all.Length; at++)
        {
            var (wasInAddress, wasInQuery) = (IsInAddress, IsInQuery);
            var letter = all[at];
            if (letter <= ' ')
            {
                isInPlain = false;
                place = 0;
                if (letter is '\n' or '\r') awaited = 0;
            }
            else if (letter is '>' or '"' or '\'')
            {
                awaited &= ~SignAt(all, at, '>');
                place = 0;
            }
            else if (letter is ':' or '/' && BeginningAt(all, at) is >= 0 and var begins)
            {
                awaited |= SignAt(all, begins - 1, '<');
                isInPlain |= awaited == 0;
                place = IsInQuery ? place : 1;
            }
            else if (!(letter == ';' && all.AsSpan(0, at).EndsWith("&amp")))
            {
                place = PlaceBehind(letter, place);
            }
            var isSame = IsInAddress == wasInAddress;
            if (isSame && IsInQuery == wasInQuery) continue;
            // Before a backslash that ends a query, since a name can stand behind it (`\nEMAIL_1`).
            var end = isSame ? at : at + 1;
            restored.Append(Put(all[done..end], wasInAddress, wasInQuery));
            done = end;
        }
        restored.Append(Put(all[done..], IsInAddress, IsInQuery));
        last = all[Math.Max(0, all.Length - 3)..];
        return restored.ToString();
    }

    /// <summary>
    /// Where it goes on behind a letter. 0: in no address. 1: in one, before its <c>?</c>. 2: in its query, before
    /// the <c>=</c> of a field. 6: in that field's value. 3 and 4: before the <c>?</c> and behind it, but a sign
    /// came that can stand in an address and behind one, such as a comma. 5: the name of a field has begun that
    /// leads back into the query with its <c>=</c>. Brackets and <c>$</c> belong to a field's name
    /// (<c>filter[email]=</c>, <c>$filter=</c>), never to its value.
    /// </summary>
    private static int PlaceBehind(char letter, int place) => letter switch
    {
        _ when place == 0 => 0,
        _ when char.IsAsciiLetterOrDigit(letter) || "-._~:/#%@+".Contains(letter) => place,
        '"' or '\'' or '<' or '>' or '`' or '\\' => 0,
        '?' => place is 1 ? 2 : place is 3 or 4 ? 5 : place,
        '&' => place is 4 ? 5 : place is 6 ? 2 : place,
        '=' => place is 2 or 5 ? 6 : place,
        '[' or '$' when place is 2 or 5 => 5,
        ']' when place is 5 => 5,
        _ => place is 1 or 3 ? 3 : 4,
    };

    /// <summary>Where the address begins that one can see at the : of http: or https:, or at the second / of //; or -1.</summary>
    private static int BeginningAt(string text, int at)
    {
        if (text[at] == '/') return at > 0 && text[at - 1] == '/' && (at < 2 || text[at - 2] != ':') ? at - 1 : -1;
        var begins = at > 0 && text[at - 1] is 's' or 'S' ? at - 5 : at - 4;
        return begins >= 0 && text.AsSpan(begins, 4).Equals("http", StringComparison.OrdinalIgnoreCase) ? begins : -1;
    }

    /// <summary>A bit for each kind of sign, 0 for none. One behind a backslash is a kind of its own, as in HTML in JSON.</summary>
    private static int SignAt(string text, int at, char bracket)
    {
        if (at < 0) return 0;
        var sign = text[at] == bracket ? 1 : text[at] == '"' ? 2 : text[at] == '\'' ? 4 : 0;
        return at > 0 && text[at - 1] == '\\' ? sign << 3 : sign;
    }

    private string Put(string text, bool inAddress, bool inQuery) => Finds().Replace(text, find =>
    {
        var name = Underscores().Replace(find.Value, ""); // Markdown's _EMAIL_1_
        return valueOf(name, inAddress, inQuery) is { } value ? find.Value.Replace(name, value) : find.Value;
    });

    // A word, or before it an escape that code has in a text (`\nEMAIL_1`, `%20EMAIL_1`), whose letters aren't the word's.
    [GeneratedRegex(@"\\(?:u[0-9A-Fa-f]{4}|x[0-9A-Fa-f]{2}|[nrt])|%[0-9A-Fa-f]{2}|[A-Za-z0-9_]+")]
    private static partial Regex Finds();

    [GeneratedRegex(@"\A_{1,3}|_{1,3}\z")]
    private static partial Regex Underscores();

    [GeneratedRegex(@"""[^""\\]*(?:\\.[^""\\]*)*""")]
    private static partial Regex JsonString();

    // Nothing but one fence, as most AIs write JSON.
    [GeneratedRegex(@"\A[ \t\r\n]*```(?:[Jj][Ss][Oo][Nn])?\r?\n(.*)```[ \t\r\n]*\z", RegexOptions.Singleline)]
    private static partial Regex Fence();
}
