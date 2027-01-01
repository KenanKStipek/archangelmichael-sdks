// Does with the SDK what cases/run.mjs says, line by line (cases/README.md).
using System.Collections.Concurrent;
using System.Text.Json;
using System.Text.Json.Nodes;
using ArchangelMichael;

if (args is ["own"]) return await Own.RunAsync();

var clients = new ConcurrentDictionary<string, ArchangelClient>();
var results = new ConcurrentDictionary<string, Safe>();
var clock = new Clock();
Memory.Clock = clock;
var output = Console.OpenStandardOutput();

while (Console.In.ReadLine() is { } line)
    _ = Task.Run(() => ObeyAsync(line)); // each order in a thread of its own, as a web server does it
return 0;

async Task ObeyAsync(string line)
{
    using var read = JsonDocument.Parse(line);
    var order = new Order(read.RootElement);
    var reply = new JsonObject { ["nr"] = order.Number("nr") };
    try
    {
        var got = await GotAsync(order);
        if (got is null) reply["unknown"] = true;
        else reply["got"] = got;
    }
    catch (Exception e)
    {
        reply["error"] = Told(e);
    }
    var bytes = JsonSerializer.SerializeToUtf8Bytes(reply);
    lock (output)
    {
        output.Write([.. bytes, (byte)'\n']);
        output.Flush();
    }
}

async Task<JsonNode?> GotAsync(Order o)
{
    var on = o.Text("on") ?? "";
    var (secrets, links) = (o.Is("secrets"), o.Is("links"));
    switch (o.Text("do"))
    {
        case "begin":
            clients.Clear();
            results.Clear();
            clock.Later = TimeSpan.Zero;
            Service.Since = long.MinValue / 2;
            return new JsonObject();
        case "client":
            clients[o.Text("as")!] = new ArchangelClient(o.Text("key"), o.Text("url"));
            return new JsonObject();
        case "check":
            var safe = clients.TryGetValue(on, out var client)
                ? o.Has("text")
                    ? await client.CheckAsync(o.Text("text")!, o.Json("known"))
                    : await client.CheckAsync(o.Messages(), o.Json("known"))
                : o.Has("text")
                    ? await results[on].CheckAsync(o.Text("text")!)
                    : await results[on].CheckAsync(o.Messages());
            results[o.Text("as")!] = safe;
            return Look(safe);
        case "look":
            return Look(results[on]);
        case "restore":
            return results[on].Restore(o.Text("text")!, secrets, links);
        case "restore_stream":
            var pieces = o.Texts("pieces");
            var count = 0;
            var all = new JsonArray();
            await foreach (var piece in results[on].RestoreStreamAsync(EachAsync(pieces, () => count++), secrets, links))
                all.Add(new JsonArray(count, piece));
            return all;
        case "restore_cuts":
            return await CutsAsync(results[on], Letters(o.Text("text")!), secrets, links);
        case "restore_tool":
            return results[on].RestoreTool(o.Text("text")!, secrets, leaveNames: o.Is("leave_names"));
        case "clock":
            clock.Later += TimeSpan.FromSeconds(o.Number("seconds"));
            return new JsonObject();
        case "fill":
            for (var i = 0; i < o.Number("chats"); i++)
                await clients[on].CheckAsync($"{i} {new string('x', o.Number("letters"))}");
            return new JsonObject();
        case "spoil":
            Spoil(results[on]);
            return new JsonObject();
        default:
            return null;
    }
}

static JsonNode Look(Safe safe) => new JsonObject
{
    ["ok"] = safe.Ok,
    ["text"] = OrError(() => safe.Text),
    ["messages"] = OrError(() => JsonSerializer.SerializeToNode(safe.Messages)),
    ["found"] = new JsonArray(safe.Found.Select(f => new JsonObject
    {
        ["message"] = f.Message,
        ["start"] = f.Start,
        ["end"] = f.End,
        ["names"] = JsonSerializer.SerializeToNode(f.Names),
        ["text"] = f.Text,
    }).ToArray<JsonNode>()),
    ["attack"] = safe.Attack,
    ["known"] = JsonNode.Parse(safe.GetKnown()),
    ["printed"] = $"{safe}\n{JsonSerializer.Serialize(safe)}\n{JsonSerializer.Serialize<object>(safe)}",
};

static JsonNode? OrError(Func<JsonNode?> read)
{
    try
    {
        return read();
    }
    catch (Exception e)
    {
        return new JsonObject { ["error"] = Told(e) };
    }
}

static JsonNode Told(Exception e)
{
    var data = string.Join('\n', e.Data.Keys.Cast<object>().Select(key => $"{key} {e.Data[key]}"));
    var each = e.GetType().GetProperties().Select(p => $"{p.Name}: {p.GetValue(e)}");
    var printed = string.Join('\n', [e.ToString(), e.GetBaseException().ToString(), data, .. each]);
    return e is ArchangelException own
        ? new JsonObject
        {
            ["code"] = own.Code,
            ["status"] = own.Status,
            ["id"] = own.Id,
            ["field"] = own.Field,
            ["message"] = own.Message,
            ["printed"] = printed,
        }
        : new JsonObject { ["other"] = true, ["printed"] = printed };
}

// As one piece for each letter, and cut at every place into two and into three.
static async Task<JsonNode> CutsAsync(Safe safe, List<string> letters, bool secrets, bool links)
{
    var results = new HashSet<string>();
    var cuts = 0;
    await TryAsync([.. letters]);
    for (var i = 1; i < letters.Count; i++)
    {
        await TryAsync(Part(0, i), Part(i, letters.Count));
        for (var j = i + 1; j < letters.Count; j++)
            await TryAsync(Part(0, i), Part(i, j), Part(j, letters.Count));
    }
    return new JsonObject { ["results"] = JsonSerializer.SerializeToNode(results), ["cuts"] = cuts };

    string Part(int from, int to) => string.Concat(letters[from..to]);

    async Task TryAsync(params string[] pieces)
    {
        cuts++;
        var all = "";
        await foreach (var piece in safe.RestoreStreamAsync(EachAsync(pieces, () => { }), secrets, links)) all += piece;
        results.Add(all);
    }
}

static async IAsyncEnumerable<string> EachAsync(IEnumerable<string> pieces, Action count)
{
    await Task.CompletedTask;
    foreach (var piece in pieces)
    {
        count();
        yield return piece;
    }
}

static List<string> Letters(string text)
{
    var letters = new List<string>();
    for (var i = 0; i < text.Length; i += letters[^1].Length)
        letters.Add(text.Substring(i, i + 1 < text.Length && char.IsSurrogatePair(text, i) ? 2 : 1));
    return letters;
}

// Everything that a program could try: the lists are for reading, so nothing of it may work.
static void Spoil(Safe safe)
{
    Try(() => ((IList<Message>)safe.Messages)[0] = new("assistant", "spoilt"));
    Try(() => ((IList<Message>)safe.Messages).Add(new("assistant", "spoilt")));
    Try(() => ((IList<Found>)safe.Found).Add(new(0, 0, 0, ["spoilt"], null)));
    Try(() => ((IList<Found>)safe.Found)[0] = new(0, 0, 0, ["spoilt"], null));

    static void Try(Action spoil)
    {
        try
        {
            spoil();
            throw new InvalidOperationException("a list of the result's can be changed");
        }
        catch (NotSupportedException)
        {
        }
    }
}

internal sealed class Clock : TimeProvider
{
    internal TimeSpan Later { get; set; }

    public override DateTimeOffset GetUtcNow() => base.GetUtcNow() + Later;
}

internal readonly struct Order(JsonElement order)
{
    internal bool Has(string name) => order.TryGetProperty(name, out var value) && value.ValueKind != JsonValueKind.Null;
    internal bool Is(string name) => Has(name) && order.GetProperty(name).GetBoolean();
    internal int Number(string name) => order.GetProperty(name).GetInt32();
    internal string? Json(string name) => Has(name) ? order.GetProperty(name).GetRawText() : null;
    internal string? Text(string name) => Has(name) ? TextOf(order.GetProperty(name)) : null;
    internal string[] Texts(string name) => order.GetProperty(name).EnumerateArray().Select(TextOf).ToArray();

    internal List<Message> Messages() => order.GetProperty("messages").EnumerateArray().Select(message =>
    {
        var m = new Order(message);
        return new Message(m.Text("role")!, m.Text("content")!)
        {
            Name = m.Text("name"),
            ToolCallId = m.Text("tool_call_id"),
            Id = m.Text("id"),
        };
    }).ToList();

    // .NET's own reader refuses half a character.
    private static string TextOf(JsonElement text) => ArchangelMichael.Json.Unquoted(text.GetRawText());
}
