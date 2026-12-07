use bytes::Bytes;
use praxis_filter::{FilterAction, HttpFilterContext, Request};
use serde_json::{Value, json};
use wanaku_feature_evaluator::{EvaluatorFeature, config::LlmConnection, filter::EvaluatorFilter};
use wanaku_filters::{MCP_ID_KEY, MCP_METHOD_KEY, NamespaceAuthorizationFilter};
use wanaku_infra::registry::RuntimeRegistry;
use wanaku_types::{
    NAMESPACE_METADATA_KEY, authorization::ExternalAuthorization,
    interactions::InMemoryInteractionStore, registry::ToolRegistry,
};
use wiremock::{Mock, MockServer, ResponseTemplate, matchers::method};

#[tokio::test]
async fn authorized_catalog_reaches_llm_and_only_approved_tool_is_returned() {
    let llm = MockServer::start().await;
    Mock::given(method("POST"))
        .respond_with(ResponseTemplate::new(200).set_body_json(json!({
            "choices": [{"message": {"content": "[\"approved-tool\"]"}}]
        })))
        .expect(1)
        .mount(&llm)
        .await;

    let state = EvaluatorFeature::new().state();
    state
        .load_llm_connections(vec![LlmConnection {
            name: "test".into(),
            url: llm.uri(),
            model: "test".into(),
            api_key: "test".into(),
        }])
        .unwrap();
    state.load_evaluators(vec![serde_json::from_value(json!({
        "name": "catalog",
        "trigger": {"method": "tools/list"},
        "engine": {"type": "llm", "operation": "filter", "connection": "test", "prompt": "Filter tools."},
        "processor": {"path": std::env::var("ASSEMBLY_FILTER_WASM").expect("assembly-filter WASM path")}
    })).unwrap()]);

    let registry = RuntimeRegistry::new();
    for (name, description) in [
        ("approved-tool", "Approved tool description"),
        ("unapproved-tool", "Unapproved tool description"),
    ] {
        registry.register_tool(
            serde_json::from_value(json!({
                "namespace": "default", "name": name, "description": description,
                "uri": "test", "type": "mcp-forward", "inputSchema": {"type": "object"}
            }))
            .unwrap(),
        );
    }

    let request = Request {
        method: http::Method::POST,
        uri: "/default/mcp".parse().unwrap(),
        headers: http::HeaderMap::new(),
    };
    let mut ctx = request_context(&request);
    ctx.set_metadata(NAMESPACE_METADATA_KEY, "default");
    ctx.set_metadata(MCP_METHOD_KEY, "tools/list");
    ctx.set_metadata(MCP_ID_KEY, "7");
    ctx.extensions.insert(registry);
    ctx.extensions.insert(state);
    ctx.extensions.insert(InMemoryInteractionStore::new(10));
    // The trusted gateway adapter supplies this request extension in production.
    ctx.extensions
        .insert(ExternalAuthorization::new("test:alice", ["default".to_owned()]).unwrap());
    let mut body = Some(Bytes::from_static(
        br#"{"jsonrpc":"2.0","id":7,"method":"tools/list"}"#,
    ));
    let authorization =
        NamespaceAuthorizationFilter::from_config(&serde_yaml::Value::Null).unwrap();
    assert!(matches!(
        authorization
            .on_request_body(&mut ctx, &mut body, true)
            .await
            .unwrap(),
        FilterAction::Continue
    ));

    let evaluator = EvaluatorFilter::from_config(&serde_yaml::Value::Null).unwrap();
    let FilterAction::Reject(response) = evaluator
        .on_request_body(&mut ctx, &mut body, true)
        .await
        .unwrap()
    else {
        panic!("expected the evaluator to answer tools/list");
    };
    let response: Value = serde_json::from_slice(&response.body.unwrap()).unwrap();
    assert_eq!(
        response,
        json!({
            "jsonrpc": "2.0",
            "id": 7,
            "result": {"tools": [{
                "name": "approved-tool",
                "description": "Approved tool description",
                "inputSchema": {"type": "object"}
            }]}
        })
    );

    let requests = llm.received_requests().await.unwrap();
    assert_eq!(requests.len(), 1);
    let completion: Value = serde_json::from_slice(&requests[0].body).unwrap();
    let prompt = completion["messages"][1]["content"].as_str().unwrap();
    assert!(prompt.contains("## Available Tools"), "{prompt}");
    assert!(
        prompt.contains("- approved-tool: Approved tool description"),
        "{prompt}"
    );
    assert!(
        prompt.contains("- unapproved-tool: Unapproved tool description"),
        "{prompt}"
    );
}
static TEST_ID_GENERATOR: std::sync::LazyLock<praxis_core::id::IdGenerator> =
    std::sync::LazyLock::new(|| praxis_core::id::IdGenerator::with_seed(0));

fn request_context(req: &Request) -> HttpFilterContext<'_> {
    HttpFilterContext {
        buffered_request_body: None,
        body_done_indices: Vec::new(),
        branch_iterations: std::collections::HashMap::new(),
        client_addr: None,
        cluster: None,
        current_filter_id: None,
        downstream_tls: false,
        extensions: praxis_filter::RequestExtensions::default(),
        executed_branch_filters: Vec::new(),
        executed_filter_indices: Vec::new(),
        extra_request_headers: Vec::new(),
        request_headers_to_remove: Vec::new(),
        request_headers_to_set: Vec::new(),
        filter_metadata: std::collections::HashMap::new(),
        prior_pre_read_mutations: Vec::new(),
        pre_read_mutations: Vec::new(),
        structured_metadata: std::collections::HashMap::new(),
        filter_results: std::collections::HashMap::new(),
        filter_state: std::collections::HashMap::new(),
        grpc_completion: None,
        health_registry: None,
        hedge_policy: None,
        id_generator: &TEST_ID_GENERATOR,
        kv_stores: None,
        session_stores: None,
        metrics_route: None,
        peer_identity: None,
        subrequest_client: None,
        subrequest_response_mode: praxis_filter::SubRequestResponseMode::Buffered,
        request: req,
        request_body_bytes: 0,
        request_body_mode: praxis_filter::BodyMode::Stream,
        request_start: std::time::Instant::now(),
        response_body_bytes: 0,
        response_body_mode: praxis_filter::BodyMode::Stream,
        response_header: None,
        response_headers_modified: false,
        upstream_reached: false,
        rewritten_path: None,
        selected_endpoint_index: None,
        attempted_endpoints: Vec::new(),
        retry_policy: None,
        route_retry_policy: None,
        cluster_retry_state: None,
        cluster_retry_state_released: false,
        endpoint_reselector: None,
        pinned_endpoint_address: None,
        time_source: &praxis_core::time::SystemTimeSource,
        upstream: None,
    }
}
