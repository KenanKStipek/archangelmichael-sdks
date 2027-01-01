# frozen_string_literal: true

require "json"

module ArchangelMichael
  # What all the results of one chat share: the names, and whose turn it is.
  class Chat # :nodoc: all
    HOUR = 3600

    attr_reader :now

    def self.start(service, given, known)
      sent = Messages.prepared(given)
      finish = Service.now + Service::LIMIT
      now = known.nil? ? check_only_new(service, sent, finish) : service.check_all(sent, copied(known), finish).first
      Safe.new(new(service, now), sent, now)
    end

    def initialize(service, now)
      @service = service
      @now = now
      @turn = Mutex.new
    end

    # One after the other: two at once could give two people one name.
    def check(given)
      sent = Messages.prepared(given)
      now = @turn.synchronize { @now = @service.check_all(sent, @now.known, Service.now + Service::LIMIT).first }
      Safe.new(self, sent, now)
    end

    class << self
      private

      # As it is now, whatever the program does with it later.
      def copied(known)
        copy = begin
          JSON.parse(JSON.generate(known), freeze: true)
        rescue JSON::JSONError
          nil
        end
        return copy if Service.known?(copy)

        Error.raise_bare Error.new("invalid_request", "known has to be what `known` gave", field: "known")
      end

      # Checks a chat that comes whole each time, without sending again what was checked before.
      def check_only_new(service, messages, finish)
        keys = Memory.keys_of(service.address, service.key, messages)
        count = messages.size # of the longest beginning that is remembered
        count -= 1 until count.zero? || (before = Memory.recall(keys[count - 1]))
        fresh = before && Memory.now - before.whole < HOUR
        return before if fresh && count == messages.size

        # Once an hour all of it, so that changed guardrails reach old messages too.
        checked, whole = service.check_all(messages, before&.known, finish, fresh ? before : nil)
        # `found` is what this check found.
        if checked.contents && !whole
          checked = before.and(checked, messages.drop(count)).with(found: checked.found, whole: before.whole)
        end
        Memory.remember(keys.last, checked, before && keys[count - 1]) if checked.contents
        checked
      end
    end
  end

  module Messages # :nodoc: all
    FIELDS = %i[role content name tool_call_id id].freeze

    class << self
      # The messages as they are now, whatever the program does with its list later. What we can't check is an error.
      def prepared(given)
        messages = given.is_a?(String) ? [{ role: "user", content: given }] : given
        wrong("messages", "check takes a text or a list of messages") unless messages.is_a?(Array)
        wrong("messages", "There is no message to check") if messages.empty?
        messages.each_with_index.map { |message, i| one(message, "messages[#{i}]") }
      end

      private

      def one(given, at)
        wrong(at, "#{at} has to be a Hash with role and content") unless given.is_a?(Hash)
        message = given.compact.to_h { |field, value| [field.to_s, value] }
        message.each_key { |field| not_checked(at, field) unless FIELDS.include?(field.to_sym) }
        message = message.transform_keys(&:to_sym)
        role, content = message.values_at(:role, :content)
        role = role.to_s if role.is_a?(Symbol)
        wrong("#{at}.role", "#{at}.role has to be a text, such as user") unless role.is_a?(String)
        what = "Send each text as a message of its own, and no images"
        wrong("#{at}.content", "#{at}.content has to be a text. #{what}") unless content.is_a?(String)
        message.merge(role: valid(role), content: valid(content))
      end

      # Half a character, as a cut emoji leaves one, becomes U+FFFD: it can't be sent.
      def valid(text) = Restore.bytes(text).force_encoding(Encoding::UTF_8).scrub("\uFFFD").freeze

      def not_checked(at, field)
        # A field's name can be a text of somebody's, by mistake.
        plain = field.match?(/\A[A-Za-z0-9_-]{1,40}\z/)
        what = "Leave it out: a message has role, content, name, tool_call_id and id"
        what = "Keep this message in your own list, and check the tool's result with check(next)" if field == "tool_calls"
        wrong(plain ? "#{at}.#{field}" : at, "#{plain ? "#{at}.#{field}" : "A field of #{at}"} can't be checked. #{what}")
      end

      def wrong(field, sentence)
        Error.raise_bare Error.new("invalid_request", sentence, field:)
      end
    end
  end
  private_constant :Chat, :Messages
end
