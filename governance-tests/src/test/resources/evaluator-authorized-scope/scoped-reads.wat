;; With the tool selector as input, check the host reads and propose both the
;; local duplicate and a foreign-only tool. Empty selection leaves discovery alone.
(component
  (import "wanaku:evaluator/registry" (instance $registry
    (type $tool (record
      (field "name" string)
      (field "description" string)
      (field "uri" string)
      (field "tool-type" string)
      (field "namespace" (option string))))
    (export "tool-entry" (type $entry (eq $tool)))
    (export "get-tool" (func (param "name" string) (result (option $entry))))
    (export "list-tools-in-namespace" (func (param "namespace" string) (result (list $entry))))))
  (import "wanaku:evaluator/conversation" (instance $conversation
    (type $record (record (field "role" string) (field "content" string)))
    (export "message" (type $message (eq $record)))
    (export "get-history" (func (param "conversation-id" string) (result (list $message))))))
  (import "wanaku:evaluator/response" (instance $response
    (export "filter-tools" (func (param "tool-names" (list string))))))
  (alias export $registry "get-tool" (func $get-tool))
  (alias export $registry "list-tools-in-namespace" (func $list-namespace))
  (alias export $conversation "get-history" (func $history))
  (alias export $response "filter-tools" (func $filter-tools))
  (core module $allocator
    (memory (export "memory") 1)
    (global $next (mut i32) (i32.const 1024))
    (func (export "realloc") (param i32 i32 i32) (param $size i32) (result i32)
      (local $pointer i32)
      (local.set $pointer (global.get $next))
      (global.set $next
        (i32.and
          (i32.add (i32.add (global.get $next) (local.get $size)) (i32.const 7))
          (i32.const -8)))
      (local.get $pointer)))
  (core instance $allocation (instantiate $allocator))
  (alias core export $allocation "memory" (core memory $memory))
  (alias core export $allocation "realloc" (core func $realloc))
  (core func $lower-get-tool (canon lower (func $get-tool) (memory $memory) (realloc $realloc)))
  (core func $lower-list-namespace (canon lower (func $list-namespace) (memory $memory) (realloc $realloc)))
  (core func $lower-history (canon lower (func $history) (memory $memory) (realloc $realloc)))
  (core func $lower-filter-tools (canon lower (func $filter-tools) (memory $memory) (realloc $realloc)))
  (core instance $host
    (export "memory" (memory $memory))
    (export "get-tool" (func $lower-get-tool))
    (export "list-namespace" (func $lower-list-namespace))
    (export "history" (func $lower-history))
    (export "filter-tools" (func $lower-filter-tools)))
  (core module $processor
    (import "host" "memory" (memory 1))
    (import "host" "get-tool" (func $get-tool (param i32 i32 i32)))
    (import "host" "list-namespace" (func $list-namespace (param i32 i32 i32)))
    (import "host" "history" (func $history (param i32 i32 i32)))
    (import "host" "filter-tools" (func $filter-tools (param i32 i32)))
    (data (i32.const 64) "scope_shared_tool")
    (data (i32.const 84) "capture_isolated_tool")
    (data (i32.const 104) "scope-other")
    (func $assert-equal (param $actual i32) (param $expected i32)
      (if (i32.ne (local.get $actual) (local.get $expected)) (then unreachable)))
    (func (export "evaluate")
      (param i32 i32 i32 i32 i32 i32 i32 i32 i32)
      (param $llm-result i32) (param $llm-length i32)
      (param $conversation-present i32) (param $conversation-id i32) (param $conversation-length i32)
      (local $user-message i32)
      (if (i32.eq (local.get $llm-length) (i32.const 2))
        (then
          (call $assert-equal (i32.load16_u (local.get $llm-result)) (i32.const 0x5d5b)) ;; []
          (return)))
      (call $assert-equal (local.get $llm-length) (i32.const 45))

      ;; option<tool-entry> starts with its tag. Its aligned payload starts at
      ;; byte 4, with the description pointer after the name pair.
      (call $get-tool (i32.const 64) (i32.const 17) (i32.const 0))
      (call $assert-equal (i32.load8_u (i32.const 0)) (i32.const 1))
      (call $assert-equal (i32.load (i32.load (i32.const 12))) (i32.const 0x6f636552)) ;; Reco

      ;; List returns are a pointer and a length at offsets 0 and 4.
      (call $list-namespace (i32.const 104) (i32.const 11) (i32.const 0))
      (call $assert-equal (i32.load (i32.const 4)) (i32.const 0))

      ;; Capture stores system and user messages. Each record has two string
      ;; pairs (role, content). Additional peer or anonymous rows are forbidden.
      (call $assert-equal (local.get $conversation-present) (i32.const 1))
      (call $history (local.get $conversation-id) (local.get $conversation-length) (i32.const 0))
      (call $assert-equal (i32.load (i32.const 4)) (i32.const 2))
      (local.set $user-message (i32.add (i32.load (i32.const 0)) (i32.const 16)))
      (call $assert-equal (i32.load (i32.load (local.get $user-message))) (i32.const 0x72657375)) ;; user
      (call $assert-equal (i32.load offset=12 (local.get $user-message)) (i32.const 25))
      (call $assert-equal (i32.load (i32.load offset=8 (local.get $user-message))) (i32.const 0x656e776f)) ;; owne

      ;; The host must independently scope the response. This list intentionally
      ;; contains a tool name the registry would refuse to return to this guest.
      (i32.store (i32.const 0) (i32.const 64))
      (i32.store (i32.const 4) (i32.const 17))
      (i32.store (i32.const 8) (i32.const 84))
      (i32.store (i32.const 12) (i32.const 21))
      (call $filter-tools (i32.const 0) (i32.const 2))))
  (core instance $instance (instantiate $processor (with "host" (instance $host))))
  (alias core export $instance "evaluate" (core func $evaluate))
  (type $optional-string (option string))
  (type $argument (tuple string string))
  (type $arguments (list $argument))
  (type $context (record
    (field "method" string)
    (field "namespace" string)
    (field "tool-name" $optional-string)
    (field "arguments" $arguments)
    (field "llm-result" string)
    (field "conversation-id" $optional-string)))
  (export $public-context "evaluation-context" (type $context))
  (func (export "evaluate") (param "ctx" $public-context)
    (canon lift (core func $evaluate) (memory $memory) (realloc $realloc))))
