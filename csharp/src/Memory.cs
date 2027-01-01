using System.Buffers.Binary;
using System.Security.Cryptography;
using System.Text;

namespace ArchangelMichael;

/// <summary>What a check gave, and with it a chat as it stood then. Never changed: the next check makes a new one.</summary>
/// <param name="Id">The service's name for the check.</param>
/// <param name="Contents">Each message's text; null: refused.</param>
/// <param name="Found">What was found.</param>
/// <param name="Attack">Whether something looks like an attack.</param>
/// <param name="Secrets">The names of secrets: they go only into a tool that the program names.</param>
/// <param name="NotInAnswers">The names that stay in an answer.</param>
/// <param name="NotInTools">The names that may not go into a tool.</param>
/// <param name="NotInLinks">The names that stay in a web address of an answer.</param>
/// <param name="Known">null: the chat has none yet.</param>
/// <param name="Whole">When all of the chat was sent.</param>
internal sealed record Checked(
    string Id,
    string[]? Contents,
    Found[] Found,
    bool Attack,
    HashSet<string> Secrets,
    HashSet<string> NotInAnswers,
    HashSet<string> NotInTools,
    HashSet<string> NotInLinks,
    Known? Known,
    DateTimeOffset Whole)
{
    /// <summary>
    /// What goes in for a name. In the query of a web address an email address has %2B: a server reads a + as a space.
    /// </summary>
    internal string? ValueOf(string name, bool inQuery) =>
        Known?.Values.GetValueOrDefault(name) is not { } value ? null
        : inQuery && name.StartsWith("EMAIL_", StringComparison.Ordinal) ? value.Replace("+", "%2B")
        : value;
}

/// <summary>
/// The chats that were checked, so that nothing is checked twice. For the whole process, since some programs make a
/// client for each request they get. In memory alone.
/// </summary>
internal static class Memory
{
    private const int MostStates = 2000; // each turn needs two, the one before it and its own: 1,000 chats
    private const long MostBytes = 32 * 1024 * 1024;

    private static readonly LinkedList<Kept> InOrder = new();
    private static readonly Dictionary<string, LinkedListNode<Kept>> ByKey = [];
    private static long bytes;

    private sealed record Kept(string Key, Checked Chat, long Bytes, string? From);

    /// <summary>What the time is; the tests move it.</summary>
    internal static TimeProvider Clock { get; set; } = TimeProvider.System;

    /// <summary>A key for each beginning of the chat: the first message, the first two, and so on.</summary>
    internal static List<string> KeysOf(Service service, IEnumerable<Message> messages)
    {
        using var hash = IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
        Span<byte> length = stackalloc byte[4];
        Add(service.Address, length);
        Add(service.Key, length);
        var keys = new List<string>();
        foreach (var message in messages)
        {
            Add(message.Role, length);
            Add(message.Content, length);
            keys.Add(Convert.ToBase64String(hash.GetCurrentHash()));
        }
        return keys;

        void Add(string text, Span<byte> length)
        {
            var utf8 = Encoding.UTF8.GetBytes(text);
            BinaryPrimitives.WriteInt32BigEndian(length, utf8.Length);
            hash.AppendData(length);
            hash.AppendData(utf8);
        }
    }

    internal static Checked? Recall(string key)
    {
        lock (InOrder)
        {
            if (!ByKey.TryGetValue(key, out var kept)) return null;
            InOrder.Remove(kept); // and to the end again: the first one is the one that wasn't used for longest
            InOrder.AddLast(kept);
            return kept.Value.Chat;
        }
    }

    /// <summary>
    /// Keeps a state of a chat, and of its older ones only the one that it came from: a long chat would push out all others.
    /// </summary>
    internal static void Remember(string key, Checked chat, string? from)
    {
        long size = Encoding.UTF8.GetByteCount(chat.Known?.Json ?? "")
            + chat.Contents!.Sum(text => (long)Encoding.UTF8.GetByteCount(text))
            + chat.Found.Sum(found => 100L + (found.Text?.Length ?? 0));
        lock (InOrder)
        {
            var before = from is null ? null : ByKey.GetValueOrDefault(from)?.Value.From;
            if (before is not null && from != key && ByKey.TryGetValue(before, out var older)) Forget(older);
            if (ByKey.TryGetValue(key, out var old)) Forget(old);
            ByKey[key] = InOrder.AddLast(new Kept(key, chat, size, from == key ? before : from));
            bytes += size;
            while (InOrder.Count > MostStates || bytes > MostBytes) Forget(InOrder.First!);
        }
    }

    private static void Forget(LinkedListNode<Kept> kept)
    {
        InOrder.Remove(kept);
        ByKey.Remove(kept.Value.Key);
        bytes -= kept.Value.Bytes;
    }
}
