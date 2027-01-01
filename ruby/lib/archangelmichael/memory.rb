# frozen_string_literal: true

require "digest"
require "json"

module ArchangelMichael
  # What a check gave, and with it a chat as it stood then. It is frozen, all the way down.
  #
  # contents: each message's text; nil: refused. known: nil: the chat has none yet. whole: when all of it was sent.
  Checked = Data.define(
    :id, :contents, :found, :attack, :secrets, :not_in_answers, :not_in_tools, :not_in_links, :known, :whole
  ) do
    def value_of(name) = known && known["values"][name]

    # The chat with what came next, which was checked now.
    def and(checked, messages)
      # `attack` is about all that came after the AI's last message.
      same_turn = messages.none? { |message| message[:role] == "assistant" }
      checked.with(
        contents: checked.contents && (contents + checked.contents),
        found: found + checked.found,
        attack: checked.attack || (same_turn && attack)
      )
    end
  end

  # For the whole process, since some programs make a client for each request they get. In memory alone.
  module Memory # :nodoc: all
    MOST_STATES = 2000 # two for each chat: before a turn and behind it
    MOST_BYTES = 32 * 1024 * 1024

    @lock = Mutex.new
    @kept = {} # the first one is the one that wasn't used for longest
    @bytes = 0
    @process = Process.pid

    class << self
      def now = Time.now.to_i

      # A key for each beginning of the chat: the first message, the first two, and so on.
      def keys_of(address, key, messages)
        sha256 = Digest::SHA256.new
        add = ->(text) { sha256 << "#{text.bytesize}:" << text }
        [address, key].each(&add)
        messages.map do |message|
          add.(message[:role])
          add.(message[:content])
          sha256.digest
        end
      end

      def recall(key)
        @lock.synchronize do
          forget_after_fork
          kept = @kept.delete(key)
          @kept[key] = kept if kept # and to the end again
          kept&.first
        end
      end

      # And of the chat the state that it came from: a program can check its last turn once more. The one before that goes.
      def remember(key, checked, from)
        size = JSON.generate([checked.contents, checked.found, checked.known]).bytesize
        @lock.synchronize do
          forget_after_fork
          older = @kept[from]&.at(2)
          from = older if from == key
          forget(older) if from != older
          forget(key)
          @kept[key] = [checked, size, from]
          @bytes += size
          forget(@kept.first[0]) while @kept.size > MOST_STATES || @bytes > MOST_BYTES
        end
      end

      private

      def forget(key)
        @bytes -= @kept.delete(key)&.at(1) || 0
      end

      # Another thread could have been in the middle of it.
      def forget_after_fork
        return if @process == Process.pid

        @process = Process.pid
        @kept = {}
        @bytes = 0
      end
    end
  end
  private_constant :Checked, :Memory
end
