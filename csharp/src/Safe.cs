using System.Diagnostics.CodeAnalysis;
using System.Runtime.Serialization;
using System.Text.Json.Serialization;
using System.Text.RegularExpressions;

namespace ArchangelMichael;

/// <summary>What all the results of one chat share: the names, and whose turn it is.</summary>
[SuppressMessage("Design", "CA1001", Justification = "Without its WaitHandle a SemaphoreSlim holds nothing to give back")]
internal sealed class Chat(Service service, Checked now)
{
    private readonly SemaphoreSlim turn = new(1);
    private volatile Checked now = now;

    internal Checked Now => now;

    /// <summary>One after the other: two at once could give two people one name.</summary>
    internal async Task<Checked> CheckAsync(Message[] messages, CancellationToken cancellationToken)
    {
        await turn.WaitAsync(cancellationToken).ConfigureAwait(false);
        try
        {
            using var call = new Call(cancellationToken);
            return now = await Parts.CheckAsync(service, messages, now.Known, call).ConfigureAwait(false);
        }
        finally
        {
            turn.Release();
        }
    }
}

/// <summary>The result of a check. The values stay in it, in memory; any number of threads can use it.</summary>
public sealed partial class Safe
{
    private const string Document = "A document, not written by the user:\n\n";
    private readonly Chat chat;
    private readonly string id;
    private readonly string text = "";
    private readonly IReadOnlyList<Message> messages = [];

    internal Safe(Chat chat, Message[] sent, Checked now)
    {
        (this.chat, id, Ok, Attack) = (chat, now.Id, now.Contents is not null, now.Attack);
        Found = Array.AsReadOnly(now.Found);
        if (now.Contents is null) return;
        text = now.Contents[^1];
        messages = Array.AsReadOnly(sent.Zip(now.Contents, Ready).ToArray());
    }

    /// <summary>Whether the messages may be sent.</summary>
    public bool Ok { get; }

    /// <summary>What was found in the messages of this check, also what was left as it is.</summary>
    public IReadOnlyList<Found> Found { get; }

    /// <summary>Whether something in this turn looks like an attack.</summary>
    public bool Attack { get; }

    // The two attributes keep both out of a log that writes objects as JSON: the first one for .NET's, the second one for
    // Json.NET.

    /// <summary>The messages, ready for your AI. Throws if they were refused.</summary>
    [JsonIgnore, IgnoreDataMember]
    public IReadOnlyList<Message> Messages => Ok ? messages : throw Refused();

    /// <summary>The text of the last message. Throws if it was refused.</summary>
    [JsonIgnore, IgnoreDataMember]
    public string Text => Ok ? text : throw Refused();

    /// <summary>
    /// The value behind each name, as JSON, to go on with later. The real values are in it: never send it to a browser.
    /// </summary>
    /// <remarks>A method, since a log that writes objects reads each property.</remarks>
    public string GetKnown() => (chat.Now.Known ?? Known.Nothing).Json;

    /// <summary>The AI's answer with the values back in it. In an answer in JSON they are written as JSON.</summary>
    /// <param name="answer">What your AI wrote.</param>
    /// <param name="secrets">Also those that came from somewhere else than your user, such as your own keys.</param>
    /// <param name="links">
    /// Also into web addresses that the value never stood in. Don't load pictures from an answer, with or without this: a
    /// picture's address can carry a value away, and names that stay names only make it harder.
    /// </param>
    public string Restore(string answer, bool secrets = false, bool links = false) =>
        Restorer.PutBack(answer, ForAnswer(chat.Now, secrets, links));

    /// <summary>The same for an answer that comes in pieces, which is always a text and never JSON.</summary>
    /// <param name="pieces">The pieces, as your AI writes them.</param>
    /// <param name="secrets">Also those that came from somewhere else than your user, such as your own keys.</param>
    /// <param name="links">Also into web addresses.</param>
    /// <param name="cancellationToken">Ends the wait.</param>
    public IAsyncEnumerable<string> RestoreStreamAsync(
        IAsyncEnumerable<string> pieces,
        bool secrets = false,
        bool links = false,
        CancellationToken cancellationToken = default) => Restorer.PutBackInStreamAsync(
            pieces, (name, inAddress, inQuery) => ForAnswer(chat.Now, secrets, links)(name, inAddress, inQuery),
            cancellationToken);

    /// <summary>
    /// The JSON that the AI wrote for a tool, with the values back in it. Throws if a secret stands in it that this tool
    /// may not have. After something looked like an attack, no tool gets one.
    /// </summary>
    /// <param name="json">The tool's input.</param>
    /// <param name="secrets">This tool needs secrets, such as one that logs in.</param>
    /// <param name="leaveNames">Don't throw: leave the secret's name there instead.</param>
    public string RestoreTool(string json, bool secrets = false, bool leaveNames = false)
    {
        var now = chat.Now;
        var (isLocked, kept) = (false, new List<string>());
        var back = Restorer.PutBackInJson(json, (name, _, inQuery) =>
        {
            var isAfterAttack = now.NotInTools.Contains(name);
            var value = now.ValueOf(name, inQuery);
            if (value is null || (!isAfterAttack && (secrets || !now.Secrets.Contains(name)))) return value;
            isLocked |= isAfterAttack;
            kept.Add(name);
            return null;
        });
        if (leaveNames || kept.Count == 0) return back;
        var why = isLocked
            ? "Something in this chat looked like an attack, so no tool gets a secret"
            : "This tool gets no secret, unless your program says secrets: true";
        throw new ArchangelException("secret_in_tool", $"{why}: {string.Join(", ", kept.Distinct())}");
    }

    /// <summary>Checks what a person typed next in this chat.</summary>
    /// <param name="next">The text.</param>
    /// <param name="cancellationToken">Ends the wait.</param>
    public Task<Safe> CheckAsync(string next, CancellationToken cancellationToken = default) =>
        CheckAsync([new Message("user", next)], cancellationToken);

    /// <summary>
    /// Checks what comes next in this chat: only what is new. A chat is one person's: never check two people's texts with
    /// the same result.
    /// </summary>
    /// <param name="next">The messages.</param>
    /// <param name="cancellationToken">Ends the wait.</param>
    public async Task<Safe> CheckAsync(IEnumerable<Message> next, CancellationToken cancellationToken = default)
    {
        var sent = ArchangelClient.Prepared(next);
        return new(chat, sent, await chat.CheckAsync(sent, cancellationToken).ConfigureAwait(false));
    }

    private static Message Ready(Message message, string content) => message.Role != "document"
        ? message with { Content = content }
        // No AI knows this role. One that answers the AI's call of a tool has to be a `tool`.
        : message with { Role = message.ToolCallId is null ? "user" : "tool", Content = Document + content };

    private static ValueOf ForAnswer(Checked now, bool secrets, bool links) => (name, inAddress, inQuery) =>
        (!secrets && now.NotInAnswers.Contains(name)) || (!links && inAddress && now.NotInLinks.Contains(name))
            ? null : now.ValueOf(name, inQuery);

    private ArchangelException Refused()
    {
        var names = Found.SelectMany(found => found.Names).Where(name => PlainName().IsMatch(name)).Distinct().Take(5);
        return new("refused", $"The text was refused: {string.Join(", ", names)}", 200, id);
    }

    [GeneratedRegex(@"\A[a-z0-9_.]+\z")]
    private static partial Regex PlainName();
}
