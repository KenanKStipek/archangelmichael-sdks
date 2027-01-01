using System.Text.Json.Serialization;

namespace ArchangelMichael;

/// <summary>One message of a chat. As JSON it is what AIs take: <c>role</c>, <c>content</c>, <c>tool_call_id</c> …</summary>
/// <param name="Role">
/// <c>user</c>, <c>assistant</c>, <c>system</c>, <c>developer</c>, <c>tool</c>, or <c>document</c> for anything to read.
/// </param>
/// <param name="Content">Its text.</param>
[JsonUnmappedMemberHandling(JsonUnmappedMemberHandling.Disallow)] // a field that we can't check isn't left out quietly
public sealed record Message(
    [property: JsonPropertyName("role")] string Role,
    [property: JsonPropertyName("content")] string Content)
{
    /// <summary>Stays with the message. It isn't sent to us, so it isn't checked.</summary>
    [JsonPropertyName("name"), JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public string? Name { get; init; }

    /// <summary>Which call of the AI's this answers. It isn't sent to us, so it isn't checked.</summary>
    [JsonPropertyName("tool_call_id"), JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public string? ToolCallId { get; init; }

    /// <summary>Stays with the message. It isn't sent to us, so it isn't checked.</summary>
    [JsonPropertyName("id"), JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public string? Id { get; init; }

    /// <summary>Without the text, so that none gets into a log by mistake.</summary>
    public override string ToString() => $"Message {{ Role = {Role} }}";
}

/// <summary>Something that was found in a message.</summary>
/// <param name="Message">Which message it is in, from 0.</param>
/// <param name="Start">Where it begins in the text that you gave, in bytes of UTF-8.</param>
/// <param name="End">Where it ends.</param>
/// <param name="Names">What it is, such as <c>sensitive.email</c> or <c>pattern.instruction_override</c>.</param>
/// <param name="Text">What stands there now; null: it was left as it is.</param>
public sealed record Found(int Message, int Start, int End, IReadOnlyList<string> Names, string? Text);
