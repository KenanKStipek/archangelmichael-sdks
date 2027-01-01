using System.Diagnostics;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;

namespace ArchangelMichael;

/// <summary>What a chat knows: the value behind each name, and the JSON as it came, also with fields that are new.</summary>
internal sealed partial record Known(string Json, Dictionary<string, string> Values)
{
    internal static readonly Known Nothing = new("""{"values":{},"state":""}""", []);

    /// <summary>Throws if it isn't what the contract says.</summary>
    internal static Known Of(JsonElement known)
    {
        _ = ArchangelMichael.Json.TextOf(known.GetProperty("state"));
        var values = new Dictionary<string, string>();
        foreach (var member in known.GetProperty("values").EnumerateObject())
        {
            var value = ArchangelMichael.Json.TextOf(member.Value);
            if (!IsName(member.Name) || value == "") throw new FormatException();
            values[member.Name] = value;
        }
        return new(known.GetRawText(), values);
    }

    internal static bool IsName(string text) => Name().IsMatch(text);

    [GeneratedRegex(@"\A[A-Z][A-Z0-9_]*_[1-9][0-9]*\z")]
    private static partial Regex Name();
}

/// <summary>One call of the program's: 10 seconds for all of it, both tries and the wait between them too.</summary>
internal sealed class Call : IDisposable
{
    private static readonly TimeSpan Limit = TimeSpan.FromSeconds(10);
    private readonly long began = Stopwatch.GetTimestamp();
    private readonly CancellationTokenSource limit;

    internal Call(CancellationToken ofProgram)
    {
        OfProgram = ofProgram;
        limit = CancellationTokenSource.CreateLinkedTokenSource(ofProgram);
        limit.CancelAfter(Limit);
    }

    internal CancellationToken OfProgram { get; }
    internal CancellationToken Token => limit.Token;
    internal TimeSpan Left => Limit - Stopwatch.GetElapsedTime(began);

    public void Dispose() => limit.Dispose();
}

/// <summary>Our service, for one key.</summary>
internal sealed class Service(Uri address, string key)
{
    private const int Largest = 32 * 1024 * 1024;
    private const int LargestBody = 1024 * 1024; // that the service takes today; the limit may grow

    // One for the whole process: a new one for each client of ours would use up the computer's connections.
    // The second one is for this computer.
    private static readonly HttpClient[] Shared = [NewHttp(isHere: false), NewHttp(isHere: true)];

    private const string NotOurs = "This isn't an answer to this check. If it says so each time, something on the way takes the "
        + "header Check-Nonce away";

    private readonly bool isHere = address.IsLoopback;

    /// <summary>When the last of the shared ones was new; the tests move it.</summary>
    internal static long Since { get; set; } = long.MinValue / 2;

    /// <summary>In milliseconds: one that is left closes its connections a minute later, so there can't be a new one each time.</summary>
    private const long Often = 5000;

    internal string Address { get; } = address.GetLeftPart(UriPartial.Authority);
    internal string Key => key;

    /// <summary>https, or this computer: a key and a text go over nothing else.</summary>
    internal static Uri AddressOf(string url)
    {
        if (Uri.TryCreate(url, UriKind.Absolute, out var u)
            && u is { UserInfo: "", PathAndQuery: "/", Fragment: "", Host: not "" }
            && (u.Scheme == "https" || (u.Scheme == "http" && u.Host is "localhost" or "127.0.0.1" or "[::1]")))
            return u;
        throw new ArchangelException("bad_address", "The address has to be https://, a name, and no more");
    }

    internal static string Written(Message m) =>
        $$"""{"role":{{Json.Quoted(m.Role)}},"content":{{Json.Quoted(m.Content)}}}""";

    internal static string Body(IEnumerable<Message> messages, Known? known) =>
        $$"""{"messages":[{{string.Join(',', messages.Select(Written))}}]""" + (known is null ? "}" : $",\"known\":{known.Json}}}");

    /// <summary>One request, tried once more where that can help. <paramref name="skipped"/>: messages before these.</summary>
    internal async Task<Checked> CheckAsync(IReadOnlyList<Message> messages, Known? known, Call call, int skipped = 0)
    {
        var whole = Memory.Clock.GetUtcNow();
        var (status, id, body) = await AskAsync(
            Encoding.UTF8.GetBytes(Body(messages, known)), call).ConfigureAwait(false);
        using var read = Json.Read(body);
        if (status != 200) throw ArchangelException.Of(status, read?.RootElement, id, skipped);
        try
        {
            if (read is not null) return Finished(read.RootElement, messages, known, skipped) with { Whole = whole };
        }
        catch (Exception e) when (e is KeyNotFoundException or InvalidOperationException or FormatException)
        {
            // It isn't what the contract says. The reader's own error could quote it.
        }
        throw ArchangelException.BadAnswer(ArchangelException.IdOf(read?.RootElement));
    }

    /// <summary>Reads what the contract says, and throws if anything of it is missing or of another kind.</summary>
    private static Checked Finished(JsonElement answer, IReadOnlyList<Message> sent, Known? before, int skipped)
    {
        var ok = answer.GetProperty("ok").GetBoolean();
        var messages = answer.GetProperty("messages");
        if (ok ? messages.GetArrayLength() != sent.Count : messages.ValueKind != JsonValueKind.Null)
            throw new FormatException();
        var contents = ok ? messages.EnumerateArray().Select((message, i) =>
            Json.TextOf(message.GetProperty("role")) == sent[i].Role
                ? Json.TextOf(message.GetProperty("content")) : throw new FormatException()).ToArray() : null;
        var known = Known.Of(answer.GetProperty("known"));
        // A name keeps its value as long as the chat lasts.
        if (ok && before is not null && before.Values.Any(v => known.Values.GetValueOrDefault(v.Key) != v.Value))
            throw new FormatException();
        var found = answer.GetProperty("found").EnumerateArray().Select(FoundOf).ToArray();
        var each = found.ToLookup(f => f.Message - skipped);
        if (ok && !sent.Select((message, i) => IsTrue(message.Content, contents![i], each[i], known)).All(isTrue => isTrue))
            throw new FormatException();
        return new(
            Json.TextOf(answer.GetProperty("id")),
            contents,
            found,
            answer.GetProperty("attack").GetBoolean(),
            [.. TextsOf(answer.GetProperty("secrets"))],
            [.. TextsOf(answer.GetProperty("not_in_answers"))],
            [.. TextsOf(answer.GetProperty("not_in_tools"))],
            [.. TextsOf(answer.GetProperty("not_in_links"))],
            known,
            default);

        Found FoundOf(JsonElement found)
        {
            var (message, start, end) = (Place("message"), Place("start"), Place("end"));
            var text = found.GetProperty("text");
            return message < sent.Count
                ? new(message + skipped, start, end, Array.AsReadOnly(TextsOf(found.GetProperty("names"))),
                    text.ValueKind == JsonValueKind.Null ? null : Json.TextOf(text))
                : throw new FormatException();

            int Place(string name) => found.GetProperty(name).GetInt32() is >= 0 and var n ? n : throw new FormatException();
        }

        static string[] TextsOf(JsonElement list) => list.EnumerateArray().Select(Json.TextOf).ToArray();
    }

    /// <summary>
    /// Whether what was found, put in at its places, makes the text out of the one that was sent. Else it's the answer to
    /// something else, or a value that should be gone still stands in it.
    /// </summary>
    private static bool IsTrue(string sent, string content, IEnumerable<Found> found, Known known)
    {
        ReadOnlySpan<byte> old = Encoding.UTF8.GetBytes(sent);
        ReadOnlySpan<byte> now = Encoding.UTF8.GetBytes(content); // what isn't explained yet
        var at = 0;
        foreach (var (_, start, end, _, text) in found)
        {
            if (text is null) continue; // it was left as it is
            if (start < at || end < start || end > old.Length) return false;
            if (!Takes(ref now, old[at..start]) || !Takes(ref now, Encoding.UTF8.GetBytes(text))) return false;
            if (Known.IsName(text))
            {
                // What it stands for was there, and SECRET_1 with a 5 behind it would be another name.
                if (!known.Values.TryGetValue(text, out var value) || now is [>= (byte)'0' and <= (byte)'9', ..]) return false;
                // In place of the value there can be escapes that the service has read (bob%40example.com), or names of ours.
                var there = Encoding.UTF8.GetString(old[start..end]);
                if (there.AsSpan().IndexOfAny('\\', '%', '&') < 0
                    && !there.Contains(value)
                    && !Restorer.PutBackInText(
                        there, (name, _, _) => known.Values.GetValueOrDefault(name)).Contains(value))
                    return false;
            }
            at = end;
        }
        return now.SequenceEqual(old[at..]);

        static bool Takes(ref ReadOnlySpan<byte> all, ReadOnlySpan<byte> beginning)
        {
            if (!all.StartsWith(beginning)) return false;
            all = all[beginning.Length..];
            return true;
        }
    }

    private async Task<(int Status, string? Id, byte[] Body)> AskAsync(byte[] body, Call call)
    {
        HttpClient? another = null;
        try
        {
            for (var isLast = false; ; isLast = true)
            {
                var http = another ?? Volatile.Read(ref Shared[isHere ? 1 : 0]);
                var answer = await AskOnceAsync(http, body, call).ConfigureAwait(false);
                call.OfProgram.ThrowIfCancellationRequested();
                if (answer is var (status, id, retryAfter, text, nonce, asked))
                {
                    if (status == 200 && nonce != asked)
                    {
                        Leave(http); // what else comes on this connection isn't ours either
                        throw new ArchangelException("bad_answer", NotOurs, status);
                    }
                    if (isLast || status is not (429 or 503) || retryAfter >= call.Left) return (status, id, text);
                    await Task.Delay(retryAfter, call.OfProgram).ConfigureAwait(false);
                }
                else if (call.Token.IsCancellationRequested)
                    throw new ArchangelException("timeout", "No answer within 10 seconds");
                else if (body.Length > LargestBody)
                    throw ArchangelException.TooLarge();
                else if (isLast)
                    throw new ArchangelException("no_connection", "The service can't be reached");
                else
                    another = NewHttp(isHere); // the other connections may be dead too, so this one has none
            }
        }
        finally
        {
            another?.Dispose();
        }
    }

    /// <summary>null: the connection broke, or the time was up.</summary>
    private async Task<(int Status, string? Id, TimeSpan RetryAfter, byte[] Body, string? Nonce, string Asked)?> AskOnceAsync(
        HttpClient http, byte[] body, Call call)
    {
        try
        {
            using var content = new ByteArrayContent(body);
            content.Headers.ContentType = new("application/json");
            using var request = new HttpRequestMessage(HttpMethod.Post, $"{Address}/v1/check") { Content = content };
            var nonce = Convert.ToBase64String(RandomNumberGenerator.GetBytes(16))[..22].Replace('+', '-').Replace('/', '_');
            request.Headers.Add("Check-Nonce", nonce); // the answer has to bring it back
            request.Headers.Authorization = new("Bearer", key);
            request.Headers.UserAgent.Add(new("archangelmichael-csharp", "0.1.0"));
            using var response = await http.SendAsync(request, HttpCompletionOption.ResponseHeadersRead, call.Token)
                .ConfigureAwait(false);
            var retryAfter = Header("Retry-After") is { Length: > 0 } said && said.All(char.IsAsciiDigit)
                ? int.TryParse(said, out var seconds) ? TimeSpan.FromSeconds(seconds) : TimeSpan.MaxValue
                : TimeSpan.FromSeconds(1);
            var text = await ReadAsync(response.Content, call.Token).ConfigureAwait(false);
            return ((int)response.StatusCode, Header("X-Request-Id"), retryAfter, text, Header("Check-Nonce"), nonce);

            string? Header(string name) =>
                response.Headers.NonValidated.TryGetValues(name, out var values) ? values.ToString() : null;
        }
        catch (Exception) // whatever it is, it isn't an answer; and .NET's own error could say more than ours may
        {
            return null;
        }
    }

    /// <summary>From now on everybody gets a client without connections, but not more than one new one in five seconds.</summary>
    private void Leave(HttpClient http)
    {
        lock (Shared)
        {
            if (Shared[isHere ? 1 : 0] != http || Environment.TickCount64 - Since < Often) return;
            Shared[isHere ? 1 : 0] = NewHttp(isHere);
            Since = Environment.TickCount64;
        }
    }

    private static async Task<byte[]> ReadAsync(HttpContent content, CancellationToken cancellationToken)
    {
        using var stream = await content.ReadAsStreamAsync(cancellationToken).ConfigureAwait(false);
        using var all = new MemoryStream();
        var piece = new byte[16 * 1024];
        for (int n; (n = await stream.ReadAsync(piece, cancellationToken).ConfigureAwait(false)) > 0;)
        {
            if (all.Length + n > Largest) return [];
            all.Write(piece, 0, n);
        }
        return all.ToArray();
    }

    private static HttpClient NewHttp(bool isHere) => new(new SocketsHttpHandler
    {
        AllowAutoRedirect = false, // a redirect would take the key and the text to somebody else
        UseCookies = false, // a process has many users, and .NET would give them one jar
        ActivityHeadersPropagator = null, // no header about the program's own traces
        UseProxy = !isHere, // HTTPS_PROXY counts, but not for this computer
        ConnectTimeout = TimeSpan.FromSeconds(10), // a connection goes on opening when nobody waits for it any more
        PooledConnectionLifetime = TimeSpan.FromMinutes(5), // or a new address of the service's would never be seen
    })
    {
        Timeout = Timeout.InfiniteTimeSpan, // Call has the limit
    };
}
