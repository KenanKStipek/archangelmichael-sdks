# frozen_string_literal: true

module ArchangelMichael
  # Any number of threads can use one.
  class Client
    # key: else ARCHANGEL_API_KEY. url: for tests, else ARCHANGEL_API_URL or our service.
    def initialize(key: nil, url: nil)
      key = (key || ENV["ARCHANGEL_API_KEY"]).to_s.strip
      Error.raise_bare Error.new("no_key", "Set ARCHANGEL_API_KEY to a key from the console") unless key.match?(/\A[!-~]+\z/)

      from_environment = ENV["ARCHANGEL_API_URL"].to_s
      url ||= from_environment.empty? ? "https://api.archangelmichael.app" : from_environment
      service = Service.new(url, key)
      # In a lambda, nothing prints it: no inspect, no YAML, no as_json of Rails.
      @service = -> { service }
    end

    # Checks a text that a person typed, or a chat: [{ role: "user", content: "..." }]. Send a chat whole each time: only
    # what is new goes to us.
    #
    # known: for a chat that you keep yourself. Then give only what is new.
    def check(messages, known: nil)
      Chat.start(@service.call, messages, known)
    end

    def inspect = "#<#{self.class}>"
  end
end
