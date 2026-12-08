;; Read the compact Patronus result from the canonical ABI's llm-result string.
;; A block includes the result so the test can check the model-specific label.
(component
  (import "wanaku:evaluator/response" (instance $response
    (export "pass" (func))
    (export "block" (func (param "reason" string)))
    (export "reject-malformed" (func (param "reason" string)))))
  (alias export $response "pass" (func $pass))
  (alias export $response "block" (func $block))
  (alias export $response "reject-malformed" (func $reject-malformed))
  (core module $storage
    (memory (export "memory") 1)
    (data (i32.const 0) "Invalid Patronus result"))
  (core instance $storage-instance (instantiate $storage))
  (alias core export $storage-instance "memory" (core memory $memory))
  (core func $pass-lowered (canon lower (func $pass)))
  (core func $block-lowered (canon lower (func $block) (memory $memory)))
  (core func $reject-lowered (canon lower (func $reject-malformed) (memory $memory)))
  (core instance $host
    (export "memory" (memory $memory))
    (export "pass" (func $pass-lowered))
    (export "block" (func $block-lowered))
    (export "reject-malformed" (func $reject-lowered)))
  (core module $processor
    (import "host" "memory" (memory 1))
    (import "host" "pass" (func $pass))
    (import "host" "block" (func $block (param i32 i32)))
    (import "host" "reject-malformed" (func $reject-malformed (param i32 i32)))
    (global $next (mut i32) (i32.const 1024))
    (func (export "realloc") (param i32 i32 i32) (param $size i32) (result i32)
      (local $pointer i32)
      (local.set $pointer (global.get $next))
      (global.set $next
        (i32.and
          (i32.add (i32.add (global.get $next) (local.get $size)) (i32.const 7))
          (i32.const -8)))
      (local.get $pointer))
    (func (export "evaluate")
      (param i32 i32 i32 i32 i32 i32 i32 i32 i32)
      (param $result i32) (param $length i32)
      (param i32 i32 i32)
      (local $cursor i32) (local $end i32)
      (local.set $cursor (local.get $result))
      (local.set $end (i32.add (local.get $result) (local.get $length)))
      (block $invalid
        (loop $scan
          (br_if $invalid (i32.gt_u (i32.add (local.get $cursor) (i32.const 13)) (local.get $end)))
          ;; Little-endian encodings of the compact JSON property and its boolean values.
          (if (i64.eq (i64.load (local.get $cursor)) (i64.const 0x3a22776f6c6c6122)) ;; "allow":
            (then
              (if (i32.eq (i32.load offset=8 (local.get $cursor)) (i32.const 0x65757274)) ;; true
                (then (call $pass) (return)))
              (if (i32.and
                    (i32.eq (i32.load offset=8 (local.get $cursor)) (i32.const 0x736c6166)) ;; fals
                    (i32.eq (i32.load8_u offset=12 (local.get $cursor)) (i32.const 101))) ;; e
                (then (call $block (local.get $result) (local.get $length)) (return)))
              (br $invalid)))
          (local.set $cursor (i32.add (local.get $cursor) (i32.const 1)))
          (br $scan)))
      (call $reject-malformed (i32.const 0) (i32.const 23))))
  (core instance $instance (instantiate $processor (with "host" (instance $host))))
  (alias core export $instance "realloc" (core func $realloc))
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
