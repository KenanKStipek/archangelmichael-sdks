// Your AI goes here. This one is anything that speaks OpenAI's format, at AI_URL.
using System.Net.Http.Json;
using System.Text.Json;
using System.Text.Json.Nodes;

static class Ai
{
    static readonly HttpClient Http = new()
    {
        BaseAddress = new(Environment.GetEnvironmentVariable("AI_URL")!),
    };

    public static async Task<JsonNode> AskForReplyAsync(IEnumerable<object> messages)
    {
        using var response = await SendAsync(new { model = "made-up", messages });
        var body = await response.Content.ReadFromJsonAsync<JsonNode>();
        return body!["choices"]![0]!["message"]!;
    }

    public static async Task<string> AskAsync(IEnumerable<object> messages) =>
        (string?)(await AskForReplyAsync(messages))["content"] ?? "";

    /// <summary>The answer in pieces, as the AI writes them.</summary>
    public static async IAsyncEnumerable<string> AskInPiecesAsync(
        IEnumerable<object> messages)
    {
        using var response = await SendAsync(
            new { model = "made-up", messages, stream = true });
        using var lines = new StreamReader(await response.Content.ReadAsStreamAsync());
        while (await lines.ReadLineAsync() is { } line)
        {
            if (!line.StartsWith("data: {", StringComparison.Ordinal)) continue;
            var delta = JsonNode.Parse(line[6..])!["choices"]![0]!["delta"]!;
            yield return (string?)delta["content"] ?? "";
        }
    }

    static async Task<HttpResponseMessage> SendAsync(object body)
    {
        var request = new HttpRequestMessage(HttpMethod.Post, "/v1/chat/completions")
        {
            Content = new StringContent(
                JsonSerializer.Serialize(body), null, "application/json"),
        };
        var response = await Http.SendAsync(
            request, HttpCompletionOption.ResponseHeadersRead);
        return response.EnsureSuccessStatusCode();
    }
}
