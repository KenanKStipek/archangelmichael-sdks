# frozen_string_literal: true

# Checks a text before you send it to an AI, and puts the real values back into its answer.
module ArchangelMichael
end

require_relative "archangelmichael/version"
require_relative "archangelmichael/error"
require_relative "archangelmichael/restore"
require_relative "archangelmichael/memory"
require_relative "archangelmichael/service"
require_relative "archangelmichael/chat"
require_relative "archangelmichael/safe"
require_relative "archangelmichael/client"
