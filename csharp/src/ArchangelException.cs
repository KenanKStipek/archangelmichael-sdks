using System.Text.Json;
using System.Text.RegularExpressions;

namespace ArchangelMichael;

/// <summary>The one error. Never a text, a value or the key in it.</summary>
public sealed partial class ArchangelException : Exception
{
    /// <summary>For your own tests: the SDK makes these itself.</summary>
    public ArchangelException(string code, string sentence, int status = 0, string id = "", string field = "")
        : base($"{sentence} ({Joined(code, status == 0 ? "" : $"HTTP {status}", id)})") =>
        (Code, Status, Id, Field) = (code, status, id, field);

    /// <summary>What went wrong, for your program: <c>refused</c>, <c>timeout</c>, <c>rate_limited</c> …</summary>
    public string Code { get; }

    /// <summary>The HTTP status of the answer; 0 if there was none.</summary>
    public int Status { get; }

    /// <summary>The id of the check, to name when you write to us; empty if there is none.</summary>
    public string Id { get; }

    /// <summary>
    /// What it is about, as <c>messages[3].content</c>, numbered as in the list that you gave to this check; or empty.
    /// </summary>
    public string Field { get; }

    internal static ArchangelException Wrong(string field, string sentence) =>
        new("invalid_request", sentence, field: field);

    /// <summary>
    /// What the service said instead of a finished check. Its own words aren't passed on, since they could repeat the
    /// text: only what has the form of a code, a place, a number or an id.
    /// </summary>
    internal static ArchangelException Of(int status, JsonElement? body, string? idOfHeader, int skipped)
    {
        var code = Matching(Member(body, "code"), CodeForm()) is { Length: > 0 } said ? said : "http_error";
        // Messages that weren't sent again count too: the program's list has them.
        var field = Number().Replace(
            Matching(Member(body, "field"), FieldForm()), n => $"{int.Parse(n.Value, null) + skipped}");
        var limit = Member(body, "limit") is { ValueKind: JsonValueKind.Number } l && l.TryGetInt64(out var most)
            ? $"at most {most}" : "";
        var id = IdOf(body) is { Length: > 0 } own ? own : Matching(idOfHeader, IdForm());
        return new(code, Joined(Says(code), field, limit), status, id, field);
    }

    /// <summary>
    /// The service says 413 and hangs up while a large text is still being sent, so its answer is often lost.
    /// </summary>
    internal static ArchangelException TooLarge() => new("body_too_large", Says("body_too_large"));

    internal static ArchangelException BadAnswer(string id) =>
        new("bad_answer", "The answer isn't a finished check", 200, Matching(id, IdForm()));

    internal static string IdOf(JsonElement? body) => Matching(Member(body, "id"), IdForm());

    private static JsonElement? Member(JsonElement? body, string name)
    {
        try
        {
            return body is { ValueKind: JsonValueKind.Object } o && o.TryGetProperty(name, out var member) ? member : null;
        }
        catch (InvalidOperationException)
        {
            return null; // .NET meets a name with half a character in it while it looks for this one
        }
    }

    private static string Matching(JsonElement? member, Regex form) =>
        member is { ValueKind: JsonValueKind.String } text ? Matching(Json.TextOf(text), form) : "";

    private static string Matching(string? text, Regex form) => text is not null && form.IsMatch(text) ? text : "";

    private static string Joined(params string[] parts) => string.Join(", ", parts.Where(part => part != ""));

    // \z, since $ also matches before a line break at the end.
    [GeneratedRegex(@"\A[a-z][a-z0-9_]{0,39}\z")]
    private static partial Regex CodeForm();

    [GeneratedRegex(@"\A(messages|known)(\[[0-9]{1,6}\])?(\.[A-Za-z0-9_-]{1,40})?\z")]
    private static partial Regex FieldForm();

    [GeneratedRegex(@"\A[A-Za-z0-9_-]{1,64}\z")]
    private static partial Regex IdForm();

    [GeneratedRegex(@"[0-9]+(?=\])")]
    private static partial Regex Number();

    private static string Says(string code) => code switch
    {
        "unauthorized" => "The service doesn't know this key",
        "plan_required" => "The account has no plan and no trial",
        "hosted_paused" => "The account's trial is used up, or its plan has ended",
        "scope_missing" => "This key may not check texts: make one in the console that may",
        "known_too_large" => "More names than one chat may have: leave that message out of the chat",
        "body_too_large" or "too_many_messages" =>
            "Cut the long text into several messages and check them in one list: this is too much at once",
        "text_too_long" => "Take a live key: one for testing checks short texts only",
        "sdk_outdated" => "This version of the SDK has a mistake: install the newest",
        "rate_limited" => "Too many checks: wait, and try again",
        "http_error" => "This wasn't an answer of the service's",
        _ => "The text was not checked",
    };
}
