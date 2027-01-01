using ArchangelMichael;

var am = new ArchangelClient();

var safe = await am.CheckAsync("Is jane@example.com right?");
var pieces = Ai.AskInPiecesAsync(safe.Messages);
await foreach (var piece in safe.RestoreStreamAsync(pieces)) Console.Write(piece);
Console.WriteLine();
