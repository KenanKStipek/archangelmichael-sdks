// What only this language can get wrong. Everything else is in cases.
using System.Collections;
using System.Diagnostics;
using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Text.Json;
using ArchangelMichael;

internal static class Own
{
    private const string Value = "jane@example.com";
    private const string Known = """{"values":{"EMAIL_1":"jane@example.com"},"state":"","later":1.50}""";

    private static readonly (string Name, Func<Task> Test)[] Tests =
    [
        ("nothing that prints an object shows a text, a value or the key", PrintedAsync),
        ("what the compiler lets through, though it warns", NullsAsync),
        ("known that isn't one", WrongKnownAsync),
        ("known goes on as it came", KnownAsItCameAsync),
        ("half a character", HalfAsync),
        ("an answer with half a character in it", HalfAnswerAsync),
        ("a message as JSON is what an AI takes, and one with another field isn't read", MessageAsJsonAsync),
        ("many threads on one client", ManyThreadsAsync),
        ("many calls at once in one chat", OneChatAsync),
        ("a list that changes while the check is under way", ChangedListAsync),
        ("a program that doesn't wait any longer", CancelledAsync),
        ("a program with a thread for its window, which it blocks", BlockedContextAsync),
        ("no header about the program's own traces", NoTraceAsync),
        ("answers without the nonce make no crowd of clients", FewClientsAsync),
        ("a proxy of the computer's: never for this computer, and it sees nothing", ProxyAsync),
    ];

    internal static async Task<int> RunAsync()
    {
        // Nobody is there: whatever went to this computer over it would fail.
        Environment.SetEnvironmentVariable("http_proxy", "http://127.0.0.1:9");
        Environment.SetEnvironmentVariable("all_proxy", "http://127.0.0.1:9");
        Environment.SetEnvironmentVariable("https_proxy", $"http://127.0.0.1:{Proxy.Port}");
        var failed = 0;
        foreach (var (name, test) in Tests)
        {
            try
            {
                await test().WaitAsync(TimeSpan.FromSeconds(60));
                Console.WriteLine($"ok      {name}");
            }
            catch (Exception e)
            {
                failed++;
                Console.WriteLine($"FAILED  {name}\n{e}");
            }
        }
        Console.WriteLine($"{Tests.Length - failed} of {Tests.Length} on .NET {Environment.Version}");
        return failed == 0 ? 0 : 1;
    }

    private static readonly Listener Proxy = new(_ => "HTTP/1.1 502 Bad Gateway\r\ncontent-length: 0\r\n\r\n");

    private static async Task PrintedAsync()
    {
        using var service = new Listener(Echo);
        var am = Client(service, out var key);
        var safe = await am.CheckAsync("Hello CANARY", Known);
        using var refusing = new Listener(_ => Answer("false", "null", Known));
        var refused = await Client(refusing, out _).CheckAsync("Hello CANARY", Known);
        var error = await ErrorAsync(() => Task.FromResult(refused.Text));

        foreach (var x in new object[] { am, refused, error, safe })
            Clean($"{x}\n{(x is Exception ? "" : JsonSerializer.Serialize(x))}", key, "CANARY");
        foreach (var message in safe.Messages) Clean($"{message}", key, "CANARY");
        // A log that writes objects (Serilog's {@safe}) reads each property, whatever stands before it. It gets the text as
        // your AI does, never a value or the key.
        foreach (var x in new object[] { am, refused, error, safe }) Clean(Dumped(x, 0), key);

        static void Clean(string printed, params string[] secrets)
        {
            foreach (var secret in secrets.Append(Value))
                Same(false, printed.Contains(secret), $"{secret} in {printed}");
        }
    }

    /// <summary>All public properties, as deep as they go.</summary>
    private static string Dumped(object? x, int depth)
    {
        if (x is null or string || x.GetType().IsPrimitive || depth > 5) return $"{x}";
        if (x is IEnumerable list) return string.Join(' ', list.Cast<object?>().Select(item => Dumped(item, depth + 1)));
        return string.Join('\n', x.GetType().GetProperties().Where(p => p.GetIndexParameters().Length == 0).Select(p =>
        {
            try
            {
                return $"{p.Name}: {(p.Name == "TargetSite" ? "" : Dumped(p.GetValue(x), depth + 1))}";
            }
            catch (Exception e)
            {
                return $"{e}";
            }
        }));
    }

    private static async Task NullsAsync()
    {
        using var service = new Listener(Echo);
        var am = Client(service, out _);
        Same("messages", (await ErrorAsync(() => am.CheckAsync((Message[])null!))).Field);
        Same("messages[0].content", (await ErrorAsync(() => am.CheckAsync((string)null!))).Field);
        Same("messages[1]", (await ErrorAsync(() => am.CheckAsync([new("user", "a"), null!]))).Field);
        Same("messages[0].role", (await ErrorAsync(() => am.CheckAsync([new(null!, "a")]))).Field);
        Same("messages[1].content", (await ErrorAsync(() => am.CheckAsync([new("user", "a"), new("user", null!)]))).Field);
        Same(0, service.Came.Count);
    }

    private static async Task WrongKnownAsync()
    {
        using var service = new Listener(Echo);
        var am = Client(service, out _);
        foreach (var known in new[]
        {
            "", "null", "[]", "{", "5", "jane@example.com", """{"EMAIL_1":"jane@example.com"}""",
            """{"values":{"EMAIL_1":"jane@example.com"}}""", """{"values":{"EMAIL_1":5},"state":""}""",
            """{"values":[],"state":""}""", """{"values":{},"state":null}""", """{"Values":{},"State":""}""",
        })
        {
            var error = await ErrorAsync(() => am.CheckAsync("Hello", known));
            Same(("invalid_request", "known"), (error.Code, error.Field), known);
            Same(false, $"{error}".Contains(Value));
        }
        Same(0, service.Came.Count);
    }

    private static async Task KnownAsItCameAsync()
    {
        using var service = new Listener(Echo);
        var safe = await Client(service, out _).CheckAsync("Hello", Known);
        Same(Known, safe.GetKnown());
        await safe.CheckAsync("More");
        Same(2, service.Came.Count(request => request.EndsWith($",\"known\":{Known}}}", StringComparison.Ordinal)));
    }

    /// <summary>A cut emoji. No case sees it here, since .NET makes U+FFFD of it wherever it writes UTF-8.</summary>
    private static async Task HalfAsync()
    {
        using var service = new Listener(Echo);
        var safe = await Client(service, out _).CheckAsync([new("us\ud83d", "Hello \ud83d")], Known);
        Same("us\ufffd Hello \ufffd", $"{safe.Messages[0].Role} {safe.Text}");
        Same("""{"a":"jane@example.com \ufffd","b":1}""", safe.RestoreTool("{\"a\":\"EMAIL_1 \ud83d\",\"b\":1}")
            .Replace("\ufffd", "\\ufffd"));
    }

    /// <summary>.NET's reader finds it only when somebody asks for the text, or looks for another name.</summary>
    private static async Task HalfAnswerAsync()
    {
        const string half = "\\ud83d";
        foreach (var json in new[]
        {
            $$"""{"{{half}}":1}""", $$"""{"code":"{{half}}","field":"{{half}}","id":"{{half}}"}""",
            $$"""{"id":"chk_1","ok":true,"messages":[{"role":"user","content":"a"}],"{{half}}":1}""",
            $$"""{"id":"{{half}}","ok":true,"known":{"state":"","values":{"{{half}}":"x"} } }""",
        })
        {
            foreach (var status in new[] { 200, 500 })
            {
                using var service = new Listener(_ => $"HTTP/1.1 {status} X\r\ncontent-length: {json.Length}\r\n\r\n{json}");
                var error = await ErrorAsync(() => Client(service, out _).CheckAsync("Hello"));
                Same(status == 200 ? "bad_answer" : "http_error", error.Code, json);
            }
        }
    }

    private static async Task MessageAsJsonAsync()
    {
        using var service = new Listener(Echo);
        var safe = await Client(service, out _).CheckAsync([new("tool", "Hello") { ToolCallId = "call_1" }]);
        const string json = """[{"role":"tool","content":"Hello","tool_call_id":"call_1"}]""";
        Same(json, JsonSerializer.Serialize(safe.Messages));
        Same(safe.Messages[0], JsonSerializer.Deserialize<Message[]>(json)![0]);
        try
        {
            JsonSerializer.Deserialize<Message>("""{"role":"assistant","content":"","tool_calls":[]}""");
        }
        catch (JsonException)
        {
            return;
        }
        throw new InvalidOperationException("tool_calls was left out quietly");
    }

    private static async Task ManyThreadsAsync()
    {
        using var service = new Listener(Echo);
        var am = Client(service, out _);
        await Parallel.ForEachAsync(Enumerable.Range(0, 400), new ParallelOptions { MaxDegreeOfParallelism = 20 },
            async (n, cancel) =>
            {
                var mine = $$"""{"values":{"EMAIL_1":"{{n}}@example.com"},"state":""}""";
                var safe = await am.CheckAsync($"{n}", mine, cancel);
                Same($"{n} {n}@example.com", $"{safe.Text} {safe.Restore("EMAIL_1")}");
                // The memory of all of them, at the same time.
                Same($"{n % 7}", (await am.CheckAsync($"{n % 7}", cancellationToken: cancel)).Text);
            });
    }

    private static async Task OneChatAsync()
    {
        var open = 0;
        using var service = new Listener(request =>
        {
            Same(1, Interlocked.Increment(ref open), "two requests at once in one chat");
            Thread.Sleep(5);
            Interlocked.Decrement(ref open);
            return Echo(request);
        });
        var safe = await Client(service, out _).CheckAsync("Hello", Known);
        var all = await Task.WhenAll(Enumerable.Range(0, 40).Select(n => Task.Run(() =>
        {
            Same(Value, safe.Restore("EMAIL_1")); // needn't wait for its turn
            return safe.CheckAsync($"{n}");
        })));
        for (var n = 0; n < all.Length; n++) Same($"{n}", all[n].Text);
    }

    private static async Task ChangedListAsync()
    {
        using var service = new Listener(Echo);
        var chat = new List<Message> { new("user", "Hello") };
        var check = Client(service, out _).CheckAsync(chat);
        chat[0] = chat[0] with { Content = "not checked" };
        chat.Add(new("user", "nor this"));
        Same("Hello", (await check).Messages.Single().Content);
    }

    private static async Task CancelledAsync()
    {
        using var hangs = new ManualResetEventSlim();
        using var service = new Listener(request =>
        {
            if (request.Contains("CANARY")) hangs.Wait(20_000);
            return Echo(request);
        });
        var safe = await Client(service, out var key).CheckAsync("Hello");
        using var cancel = new CancellationTokenSource(200);
        var first = safe.CheckAsync("CANARY", cancel.Token);
        var waiting = safe.CheckAsync("waits for its turn", cancel.Token);
        foreach (var check in new[] { first, waiting })
        {
            try
            {
                await check;
                throw new InvalidOperationException("it went on");
            }
            catch (OperationCanceledException e)
            {
                Same(false, $"{e}".Contains("CANARY") || $"{e}".Contains(key));
            }
        }
        Same("More", (await safe.CheckAsync("More")).Text); // and the turn was given on
        hangs.Set();
    }

    private static Task BlockedContextAsync() => Task.Run(() =>
    {
        // As in a window's own thread: what comes back to it is never run, since it waits.
        SynchronizationContext.SetSynchronizationContext(new Never());
        using var service = new Listener(Echo);
#pragma warning disable xUnit1031, CA1849
        var safe = Client(service, out _).CheckAsync("Hello").GetAwaiter().GetResult();
        Same("More", safe.CheckAsync("More").GetAwaiter().GetResult().Text);
#pragma warning restore xUnit1031, CA1849
    });

    private sealed class Never : SynchronizationContext
    {
        public override void Post(SendOrPostCallback d, object? state)
        {
        }
    }

    private static async Task FewClientsAsync()
    {
        using var service = new Listener(request => Echo(request).Replace("200 OK", "200 OK\r\nCheck-Nonce: another")); // two
        var am = Client(service, out _);
        Service.Since = long.MinValue / 2;
        await ErrorAsync(() => am.CheckAsync("Hello"));
        var first = Service.Since;
        Same(true, first > 0, "the first one makes a new client");
        for (var i = 0; i < 50; i++) Same("bad_answer", (await ErrorAsync(() => am.CheckAsync("Hello"))).Code);
        Same(true, Service.Since == first || Service.Since - first >= 5000);
    }

    private static async Task NoTraceAsync()
    {
        using var listener = new ActivityListener
        {
            ShouldListenTo = _ => true,
            Sample = (ref ActivityCreationOptions<ActivityContext> _) => ActivitySamplingResult.AllDataAndRecorded,
        };
        ActivitySource.AddActivityListener(listener);
        using var activity = new Activity("a page of the program's").Start();
        activity.AddBaggage("user", "jane");
        using var service = new Listener(Echo);
        await Client(service, out _).CheckAsync("Hello");
        var names = service.Came.Single().Split("\r\n\r\n")[0].Split("\r\n").Skip(1).Select(line => line.Split(':')[0]);
        Same("Authorization Check-Nonce Content-Length Content-Type Host User-Agent", string.Join(' ', names.Order()));
    }

    private static async Task ProxyAsync()
    {
        // That nothing went over http_proxy, all the tests before this one show.
        var am = new ArchangelClient("am_test_CANARY", "https://api.example.com");
        Same("no_connection", (await ErrorAsync(() => am.CheckAsync("Hello"))).Code);
        Same(2, Proxy.Came.Count);
        foreach (var request in Proxy.Came)
        {
            Same("CONNECT api.example.com:443 HTTP/1.1", request.Split("\r\n")[0]);
            Same(false, request.Contains("CANARY"));
        }
    }

    private static ArchangelClient Client(Listener service, out string key)
    {
        key = $"am_test_{Guid.NewGuid():N}";
        return new(key, $"http://127.0.0.1:{service.Port}");
    }

    private static async Task<ArchangelException> ErrorAsync<T>(Func<Task<T>> check)
    {
        try
        {
            await check();
        }
        catch (ArchangelException e)
        {
            return e;
        }
        throw new InvalidOperationException("no error");
    }

    private static void Same<T>(T wanted, T got, string about = "")
    {
        if (!EqualityComparer<T>.Default.Equals(wanted, got))
            throw new InvalidOperationException($"{got}, not {wanted} {about}");
    }

    private static string Answer(string ok, string messages, string known)
    {
        var json = $$"""
            {"id":"chk_1","ok":{{ok}},"messages":{{messages}},"found":[],"attack":false,
            "secrets":[],"not_in_answers":[],"not_in_tools":[],"not_in_links":[],"known":{{known}}}
            """;
        return $"HTTP/1.1 200 OK\r\ncontent-length: {Encoding.UTF8.GetByteCount(json)}\r\n\r\n{json}";
    }

    private static string Echo(string request)
    {
        using var asked = JsonDocument.Parse(request.Split("\r\n\r\n", 2)[1]);
        var known = asked.RootElement.TryGetProperty("known", out var k) ? k.GetRawText() : """{"values":{},"state":""}""";
        var messages = asked.RootElement.GetProperty("messages").GetRawText();
        return Answer("true", messages, known);
    }

    /// <summary>Hears HTTP on a port of this computer, notes what comes, and answers as it is told.</summary>
    private sealed class Listener : IDisposable
    {
        private readonly TcpListener tcp = new(IPAddress.Loopback, 0);
        private readonly Func<string, string> answer;
        private readonly List<string> came = [];

        internal Listener(Func<string, string> answer)
        {
            this.answer = answer;
            tcp.Start();
            _ = Task.Run(async () =>
            {
                while (true) Hear(await tcp.AcceptTcpClientAsync());
            });
        }

        internal int Port => ((IPEndPoint)tcp.LocalEndpoint).Port;

        internal List<string> Came
        {
            get
            {
                lock (came) return [.. came];
            }
        }

        public void Dispose() => tcp.Dispose();

        private void Hear(TcpClient connection) => new Thread(() =>
        {
            try
            {
                using var stream = connection.GetStream();
                var held = new List<byte>();
                var piece = new byte[65536];
                for (int n; (n = stream.Read(piece)) > 0;)
                {
                    held.AddRange(piece.AsSpan(0, n));
                    var text = Encoding.UTF8.GetString([.. held]);
                    var head = text.IndexOf("\r\n\r\n", StringComparison.Ordinal);
                    if (head < 0) continue;
                    var length = text[..head].Split("\r\nContent-Length: ") is [_, var rest]
                        ? int.Parse(rest.Split("\r\n")[0], null) : 0;
                    if (held.Count < Encoding.UTF8.GetByteCount(text[..head]) + 4 + length) continue;
                    lock (came) came.Add(text);
                    held.Clear();
                    var nonce = text.Split("\r\nCheck-Nonce: ") is [_, var behind] ? behind.Split("\r\n")[0] : "";
                    stream.Write(Encoding.UTF8.GetBytes(answer(text).Replace("\r\n\r\n", $"\r\ncheck-nonce: {nonce}\r\n\r\n")));
                }
            }
            catch (IOException)
            {
                // The client hung up.
            }
        })
        { IsBackground = true }.Start();
    }
}
