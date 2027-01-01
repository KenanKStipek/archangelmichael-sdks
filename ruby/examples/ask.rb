# Your AI goes here. This one is anything that speaks OpenAI's format, at AI_URL.

require "json"
require "net/http"

def ask_for_reply(messages)
  url = URI("#{ENV.fetch("AI_URL")}/v1/chat/completions")
  body = JSON.generate(model: "made-up", messages: messages)
  answer = Net::HTTP.post(url, body, "Content-Type" => "application/json")
  JSON.parse(answer.body, symbolize_names: true)[:choices][0][:message]
end

def ask(messages) = ask_for_reply(messages)[:content]

# The answer in pieces, as the AI writes them.
def ask_in_pieces(messages)
  return enum_for(:ask_in_pieces, messages) unless block_given?

  url = URI("#{ENV.fetch("AI_URL")}/v1/chat/completions")
  post = Net::HTTP::Post.new(url, "Content-Type" => "application/json")
  post.body = JSON.generate(model: "made-up", messages: messages, stream: true)
  lines = +""
  Net::HTTP.start(url.host, url.port) do |http|
    http.request(post) do |answer|
      answer.read_body do |bytes|
        lines << bytes
        while (line = lines.slice!(/\A.*\n/))
          next unless line.start_with?("data: {")

          yield JSON.parse(line[6..])["choices"][0]["delta"]["content"].to_s
        end
      end
    end
  end
end
