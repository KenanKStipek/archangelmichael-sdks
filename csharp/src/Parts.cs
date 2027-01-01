using System.Text;
using System.Text.RegularExpressions;

namespace ArchangelMichael;

/// <summary>A check of any length: in parts, one after the other, where the service takes no more at once.</summary>
internal static partial class Parts
{
    // What the service takes today.
    private const int MostMessages = 1000;
    private const int MostBytes = 1024 * 1024;

    private const int MostToSearch = 20_000_000;
    private const int ShortestPiece = 4; // shorter ones stand everywhere

    // They end by themselves: the service seldom needs a third or a fourth.
    private const int MostRounds = 5;

    // Only the last `user` message of a request can refuse all of it. An old one shall be withheld, as if all went at once.
    private static readonly Message Nobody = new("user", "");

    /// <summary>
    /// Checks the messages as one. If a value that is new stands in what went before anybody knew it, all of them go again,
    /// with what is known by then, until there is none: what is known goes to no AI in clear.
    /// </summary>
    /// <param name="service">Where to.</param>
    /// <param name="messages">All of them.</param>
    /// <param name="given">What the chat knows so far.</param>
    /// <param name="call">With the time for all of it.</param>
    /// <param name="before">What a check of the first ones gave, so that they needn't go.</param>
    internal static async Task<Checked> CheckAsync(
        Service service, Message[] messages, Known? given, Call call, Checked? before = null)
    {
        var known = given;
        for (var round = 1; ; (round, before) = (round + 1, null))
        {
            var contents = before?.Contents!.ToList() ?? [];
            var found = new List<Found>();
            var steps = new List<(int End, Checked Then)>(); // how far it had gone, and what was known then
            if (before is not null) steps.Add((contents.Count, before));
            var (whole, attack) = (before?.Whole ?? Memory.Clock.GetUtcNow(), before?.Attack ?? false);
            while (true)
            {
                var part = messages[contents.Count..EndOfPart(messages, contents.Count, known)];
                var end = contents.Count + part.Length;
                Message[] sent = messages[end..].Any(m => m.Role == "user") ? [.. part, Nobody] : part;
                var now = await service.CheckAsync(sent, known, call, contents.Count).ConfigureAwait(false);
                found.AddRange(now.Found.Where(f => f.Message < end));
                // Attack is about all that came after the AI's last message.
                attack = now.Attack || (attack && part.All(m => m.Role != "assistant"));
                now = now with { Found = [.. found], Attack = attack, Whole = whole };
                if (now.Contents is null) return now with { Known = given }; // a refusal changes nothing
                contents.AddRange(now.Contents.Take(part.Length));
                known = now.Known;
                steps.Add((end, now));
                if (end < messages.Length) continue;
                if (!GivesAway(steps, contents, messages)) return now with { Contents = [.. contents] };
                if (round == MostRounds) throw ArchangelException.BadAnswer(now.Id);
                break;
            }
        }
    }

    /// <summary>Which messages from <paramref name="from"/> on fit into one request; one always does.</summary>
    private static int EndOfPart(Message[] messages, int from, Known? known)
    {
        var left = MostBytes - SizeOf(Service.Body([], known));
        var room = SizeOf(Service.Written(Nobody)) + 1;
        var (end, last) = (from, from); // of the most that fits with Nobody behind it
        for (; end < messages.Length && end < from + MostMessages; end++)
        {
            left -= SizeOf(Service.Written(messages[end])) + (end > from ? 1 : 0); // a comma
            if (left < 0) break;
            if (left >= room && end < from + MostMessages - 1) last = end + 1;
        }
        return end == messages.Length ? end : Math.Max(last, from + 1);
    }

    private static int SizeOf(string json) => Encoding.UTF8.GetByteCount(json);

    /// <summary>
    /// Whether a value stands in a message that went before anybody knew it. Of a secret, a piece is enough: it can be
    /// written in another way there, or have a name in it. The app's own words stay.
    /// </summary>
    private static bool GivesAway(List<(int End, Checked Then)> steps, List<string> contents, Message[] messages)
    {
        var (values, secrets) = (steps[^1].Then.Known!.Values, steps[^1].Then.Secrets);
        var (begin, letters) = (0, 0L);
        var looks = new List<(List<string> Texts, List<string> Fresh, List<string> News)>();
        foreach (var (end, then) in steps)
        {
            var fresh = values.Where(v => !then.Known!.Values.ContainsKey(v.Key)).ToList();
            var texts = new List<string>();
            for (; begin < end; begin++)
                if (messages[begin].Role is not ("system" or "developer")) texts.Add(contents[begin]);
            letters += texts.Sum(text => (long)text.Length) * fresh.Count;
            // Also a known value that turned out to be one: `password: ` and an address.
            var news = values.Where(v => secrets.Contains(v.Key) && !then.Secrets.Contains(v.Key)).Select(v => v.Value);
            looks.Add((texts, [.. fresh.Select(v => v.Value)], [.. news]));
        }
        // To look for thousands of values in a long chat takes seconds. Then all of it goes.
        if (letters > MostToSearch) return true;
        if (looks.Any(look => look.Texts.Any(text => look.Fresh.Any(text.Contains)))) return true;
        return looks.Any(look => HasPiece(look.Texts, look.News, values, secrets));
    }

    /// <summary>Whether a piece of one of the new secrets stands in one of the texts.</summary>
    private static bool HasPiece(
        List<string> texts, List<string> news, Dictionary<string, string> values, HashSet<string> secrets)
    {
        var pieces = news.ConvertAll(PieceOf);
        if (texts.Count == 0 || pieces.Count == 0) return false;
        if (pieces.Any(piece => piece.Length < ShortestPiece)) return true;
        if (news.Any(OtherLetter().IsMatch)) return true;
        if (secrets.Count * news.Sum(one => (long)one.Length) > MostToSearch) return true;
        // The other names go back into the text: a piece can begin before one, and end in it. So does a secret that is
        // a part of a new one, there perhaps in another spelling.
        var all = news.ConvertAll(value => (Value: value, Letters: LettersOf(value)));
        bool IsPart(string value)
        {
            var letters = LettersOf(value);
            return all.Any(one => one.Value != value
                && (one.Value.Contains(value) || (one.Letters != letters && one.Letters.Contains(letters))));
        }
        var others = values.Where(v => !secrets.Contains(v.Key) || IsPart(v.Value)).ToDictionary();
        var names = Restorer.NamesLike(others.Keys);
        var left = MostToSearch / pieces.Count;
        foreach (var text in texts)
        {
            var whole = Restorer.WithValues(text, names, others, left);
            if (whole is null || OtherLetter().IsMatch(whole)) return true;
            if (pieces.Any(whole.Contains)) return true;
            left -= whole.Length;
        }
        return false;
    }

    /// <summary>
    /// The longest run of plain letters and digits in a value, the first one of equally long ones. It stays whole where
    /// the value is written in another way, as with <c>\/</c>, <c>&amp;amp;</c> or <c>%2B</c>, unless a
    /// letter itself is (see <see cref="OtherLetter"/>).
    /// </summary>
    private static string PieceOf(string value) =>
        Between().Split(value).Aggregate("", (longest, run) => run.Length > longest.Length ? run : longest);

    /// <summary>All of them, without what stands between: the same in most spellings.</summary>
    private static string LettersOf(string value) => Between().Replace(value, "");

    // What parts the runs of plain letters and digits. An escape does as a whole: no other spelling of `%2B` has the 2B;
    // and so does a letter with an accent behind it, which can be one character elsewhere.
    [GeneratedRegex(
        @"[A-Za-z0-9][\u0300-\u036F]"
        + @"|&[#A-Za-z0-9]{1,10};|\\(?:u[0-9A-Fa-f]{4}|x[0-9A-Fa-f]{2}|[nrt])|%[0-9A-Fa-f]{2}|[^A-Za-z0-9]")]
    private static partial Regex Between();

    private const string HexOfLetter = "(?:3[0-9]|[46][1-9A-Fa-f]|[57][0-9Aa])";

    // A letter or a digit of full width, or as an escape: `&#120;`, `&#x78;`, `\u0078`, `\x78`, `%78`.
    [GeneratedRegex(
        @"[\uFF10-\uFF19\uFF21-\uFF3A\uFF41-\uFF5A]"
        + "|&#0*(?:4[89]|5[0-7]|6[5-9]|[78][0-9]|90|9[7-9]|1[01][0-9]|12[0-2]);"
        + "|&#[Xx]0*" + HexOfLetter + @";|(?:\\u00|\\x|%)" + HexOfLetter)]
    private static partial Regex OtherLetter();
}
