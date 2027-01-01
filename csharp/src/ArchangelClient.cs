namespace ArchangelMichael;

/// <summary>Checks texts before they go to an AI. One for the whole program is enough; any number of threads can use it.</summary>
public sealed class ArchangelClient
{
    private static readonly TimeSpan Hour = TimeSpan.FromHours(1);
    private readonly Service service;

    /// <summary>Makes a client.</summary>
    /// <param name="key">Else ARCHANGEL_API_KEY.</param>
    /// <param name="url">For tests, else ARCHANGEL_API_URL or our service.</param>
    public ArchangelClient(string? key = null, string? url = null)
    {
        var given = (key ?? Environment.GetEnvironmentVariable("ARCHANGEL_API_KEY") ?? "").Trim();
        if (given == "" || !given.All(c => c is >= '!' and <= '~'))
            throw new ArchangelException("no_key", "Set ARCHANGEL_API_KEY to a key from the console");
        var address = url ?? Environment.GetEnvironmentVariable("ARCHANGEL_API_URL") ?? "";
        service = new(Service.AddressOf(address == "" ? "https://api.archangelmichael.app" : address), given);
    }

    /// <summary>Checks a text that a person typed.</summary>
    /// <param name="text">The text.</param>
    /// <param name="known">For a chat that you keep yourself: what <see cref="Safe.GetKnown"/> gave.</param>
    /// <param name="cancellationToken">Ends the wait.</param>
    public Task<Safe> CheckAsync(string text, string? known = null, CancellationToken cancellationToken = default) =>
        CheckAsync([new Message("user", text)], known, cancellationToken);

    /// <summary>Checks a chat. Send it whole each time: only what is new goes to us.</summary>
    /// <param name="messages">The messages.</param>
    /// <param name="known">
    /// For a chat that you keep yourself: what <see cref="Safe.GetKnown"/> gave. Then give only what is new.
    /// </param>
    /// <param name="cancellationToken">Ends the wait.</param>
    public async Task<Safe> CheckAsync(
        IEnumerable<Message> messages, string? known = null, CancellationToken cancellationToken = default)
    {
        var sent = Prepared(messages);
        var before = known is null ? null : KnownOf(known);
        using var call = new Call(cancellationToken);
        var now = await (before is null ? CheckOnlyNewAsync(sent, call) : Parts.CheckAsync(service, sent, before, call))
            .ConfigureAwait(false);
        return new(new Chat(service, now), sent, now);
    }

    /// <summary>Checks a chat that comes whole each time, without sending again what was checked before.</summary>
    private async Task<Checked> CheckOnlyNewAsync(Message[] messages, Call call)
    {
        var keys = Memory.KeysOf(service, messages);
        var count = messages.Length; // of the longest beginning that is remembered
        Checked? before = null;
        while (count > 0 && (before = Memory.Recall(keys[count - 1])) is null) count--;

        // Once an hour all of it, so that changed guardrails reach old messages too.
        var isFresh = before is not null && Memory.Clock.GetUtcNow() - before.Whole < Hour;
        if (isFresh && count == messages.Length) return before!;
        var now = await Parts.CheckAsync(service, messages, before?.Known, call, isFresh ? before : null).ConfigureAwait(false);
        if (now.Contents is not null) Memory.Remember(keys[^1], now, count > 0 ? keys[count - 1] : null);
        return now;
    }

    /// <summary>The messages as they are now, whatever the program does with its list later.</summary>
    internal static Message[] Prepared(IEnumerable<Message> messages)
    {
        if (messages is null) throw ArchangelException.Wrong("messages", "CheckAsync takes a text or a list of messages");
        var sent = messages.Select((message, i) => message switch
        {
            null => throw ArchangelException.Wrong($"messages[{i}]", $"messages[{i}] is null"),
            { Role: null } => throw ArchangelException.Wrong(
                $"messages[{i}].role", $"messages[{i}].role has to be a text, such as user"),
            { Content: null } => throw ArchangelException.Wrong(
                $"messages[{i}].content", $"messages[{i}].content has to be a text. Leave out a message without one"),
            _ => message with { Role = Json.Valid(message.Role), Content = Json.Valid(message.Content) },
        }).ToArray();
        return sent.Length > 0 ? sent : throw ArchangelException.Wrong("messages", "There is no message to check");
    }

    private static Known KnownOf(string known)
    {
        try
        {
            using var read = Json.Read(known);
            if (read is not null) return Known.Of(read.RootElement);
        }
        catch (Exception e) when (e is KeyNotFoundException or InvalidOperationException or FormatException)
        {
            // Said below, without what stands in it.
        }
        throw ArchangelException.Wrong("known", "known has to be what GetKnown gave");
    }
}
