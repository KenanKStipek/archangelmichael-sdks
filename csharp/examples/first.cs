using ArchangelMichael;

var am = new ArchangelClient(); // reads ARCHANGEL_API_KEY

var safe = await am.CheckAsync("Write to jane@example.com: her bread is ready.");
// Your AI reads: Write to EMAIL_1: her bread is ready.
var answer = await Ai.AskAsync(safe.Messages);
Console.WriteLine(safe.Restore(answer));
