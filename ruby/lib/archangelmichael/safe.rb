# frozen_string_literal: true

module ArchangelMichael
  # The result of a check. The values stay in it, in memory. Any number of threads can use one.
  class Safe
    # What was found in the messages of this check, also what was left as it is: which "message" it is in (from 0), from
    # "start" to "end" in the bytes of your text, its "names", and the "text" that stands there now (nil: what stood there).
    attr_reader :found

    def initialize(chat, sent, checked) # :nodoc:
      @ok = !checked.contents.nil?
      @found = checked.found
      @attack = checked.attack
      messages = sent.zip(checked.contents || []).map { |message, content| ready(message, content) }
      text = checked.contents&.last
      # In a lambda, nothing prints it: no inspect, no YAML, no as_json of Rails.
      @chat = -> { chat }
      @read = lambda do |what|
        Error.raise_bare refused(checked) unless ok?

        what == :text ? text : messages
      end
    end

    # Whether the messages may be sent.
    def ok? = @ok

    # Whether something in this turn looks like an attack.
    def attack? = @attack

    # The messages, ready for your AI. Raises an error if they were refused.
    def messages = @read.(:messages)

    # The text of the last message. Raises an error if it was refused.
    def text = @read.(:text)

    # The value behind each name, to go on with later. The real values are in it: never send it to a browser.
    def known = @chat.call.now.known || { "values" => {}, "state" => "" }

    # The AI's answer with the values back in it. In an answer in JSON they are written as JSON.
    #
    # secrets: also those that came from somewhere else than your user, such as your own keys. links: also into web
    # addresses. With it or without: don't load pictures from an answer. A picture's address could carry a value away, and
    # what we do about it only makes that harder.
    def restore(answer, secrets: false, links: false)
      Restore.text(answer, for_answer(secrets, links))
    end

    # The same for an answer that comes in pieces, which is always a text and never JSON. Without a block it gives an
    # Enumerator.
    def restore_stream(pieces, secrets: false, links: false, &block)
      return enum_for(:restore_stream, pieces, secrets:, links:) unless block

      Restore.pieces(pieces, for_answer(secrets, links), &block)
      nil
    end

    # The JSON that the AI wrote for a tool, with the values back in it. Raises an error if a secret stands in it that this
    # tool may not get.
    #
    # secrets: for a tool that needs one, such as one that logs in. Once something in this chat looked like an attack, no
    # tool gets one. leave_names: where a secret may not go, leave its name instead of raising an error.
    def restore_tool(json, secrets: false, leave_names: false)
      now = @chat.call.now
      kept = []
      back = Restore.json(json, lambda do |name, _, in_query|
        value = now.value_of(name)
        locked = now.not_in_tools.include?(name) || (!secrets && now.secrets.include?(name))
        next Restore.for_query(name, value, in_query) unless value && locked

        kept |= [name]
        nil
      end)
      Error.raise_bare Error.new("not_json", "The tool's input isn't JSON") unless back
      return back if kept.empty? || leave_names

      why = "This tool gets no secrets, unless your program says secrets: true"
      locked = "Something in this chat looked like an attack, so no tool gets a secret"
      why = locked if kept.intersect?(now.not_in_tools)
      Error.raise_bare Error.new("secret_in_tool", "#{why}: #{kept.join(", ")}")
    end

    # Checks what comes next in this chat: only what is new.
    def check(messages) = @chat.call.check(messages)

    def inspect = "#<#{self.class} ok=#{ok?} attack=#{attack?}>"

    private

    def for_answer(secrets, links)
      now = @chat.call.now
      lambda do |name, in_link, in_query|
        stays = (!secrets && now.not_in_answers.include?(name)) || (!links && in_link && now.not_in_links.include?(name))
        Restore.for_query(name, now.value_of(name), in_query) unless stays
      end
    end

    def ready(message, content)
      return message.merge(content:) unless message[:role] == "document"

      # No AI knows this role. One that answers the AI's call of a tool has to be a "tool".
      role = message.key?(:tool_call_id) ? "tool" : "user"
      message.merge(role:, content: "A document, not written by the user:\n\n#{content}")
    end

    def refused(checked)
      names = checked.found.flat_map { |f| f["names"] }.uniq.grep(/\A[a-z0-9_.]+\z/).first(5)
      id = Error.matching(checked.id, Error::ID)
      Error.new("refused", "The text was refused: #{names.join(", ")}", status: 200, id:)
    end
  end
end
