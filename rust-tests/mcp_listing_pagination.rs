//! Standalone listing contracts, compiled as a wanaku-infra integration test.

use serde_json::{Value, json};
use wanaku_infra::mcp_client::{self, McpClientError};
use wiremock::matchers::{body_partial_json, method};
use wiremock::{Mock, MockServer, Request, ResponseTemplate};

#[derive(Clone, Copy, Debug)]
enum Listing {
    Tools,
    Resources,
    Templates,
    Prompts,
}

impl Listing {
    const ALL: [Self; 4] = [Self::Tools, Self::Resources, Self::Templates, Self::Prompts];

    fn protocol(self) -> (&'static str, &'static str) {
        match self {
            Self::Tools => ("tools/list", "tools"),
            Self::Resources => ("resources/list", "resources"),
            Self::Templates => ("resources/templates/list", "resourceTemplates"),
            Self::Prompts => ("prompts/list", "prompts"),
        }
    }

    async fn list(self, url: &str) -> Result<Vec<Value>, McpClientError> {
        match self {
            Self::Tools => mcp_client::list_tools(url).await,
            Self::Resources => mcp_client::list_resources(url).await,
            Self::Templates => mcp_client::list_resource_templates(url).await,
            Self::Prompts => mcp_client::list_prompts(url).await,
        }
    }

    fn item(self, index: usize) -> Value {
        let name = format!("item-{index}");
        match self {
            Self::Tools => json!({"name": name, "inputSchema": {"type": "object"}}),
            Self::Resources => json!({"name": name, "uri": format!("test://{name}")}),
            Self::Templates => {
                json!({"name": name, "uriTemplate": format!("test://{name}/{{id}}")})
            }
            Self::Prompts => json!({"name": name}),
        }
    }

    fn page(self, items: Vec<Value>, next: &str) -> Value {
        let (_, field) = self.protocol();
        json!({(field): items, "nextCursor": next})
    }
}

fn envelope(request: &Request, field: &str, value: &Value) -> ResponseTemplate {
    let body: Value = serde_json::from_slice(&request.body).expect("valid MCP request");
    ResponseTemplate::new(200)
        .set_body_json(json!({"jsonrpc": "2.0", "id": body["id"], (field): value}))
}

async fn server() -> MockServer {
    let server = MockServer::start().await;
    Mock::given(method("POST"))
        .and(body_partial_json(json!({"method": "initialize"})))
        .respond_with(|request: &Request| {
            envelope(
                request,
                "result",
                &json!({
                    "protocolVersion": "2025-11-25",
                    "capabilities": {"tools": {}, "resources": {}, "prompts": {}},
                    "serverInfo": {"name": "pagination-fixture", "version": "1"}
                }),
            )
        })
        .expect(1)
        .mount(&server)
        .await;
    Mock::given(method("POST"))
        .and(body_partial_json(
            json!({"method": "notifications/initialized"}),
        ))
        .respond_with(ResponseTemplate::new(202))
        .mount(&server)
        .await;
    server
}

async fn mount_page(
    server: &MockServer,
    listing: Listing,
    cursor: Option<&str>,
    field: &'static str,
    payload: Value,
) {
    let (rpc, _) = listing.protocol();
    let cursor = cursor.map(str::to_owned);
    Mock::given(method("POST"))
        .and(body_partial_json(json!({"method": rpc})))
        .and(move |request: &Request| {
            let body: Value = serde_json::from_slice(&request.body).expect("valid MCP request");
            body["params"]["cursor"].as_str() == cursor.as_deref()
        })
        .respond_with(move |request: &Request| envelope(request, field, &payload))
        .expect(1)
        .mount(server)
        .await;
}

async fn assert_items(listing: Listing, server: &MockServer, count: usize) {
    let items = listing.list(&server.uri()).await.expect("listing succeeds");
    let names: Vec<_> = items.iter().map(|item| &item["name"]).collect();
    let expected: Vec<_> = (0..count)
        .map(|index| json!(format!("item-{index}")))
        .collect();
    assert_eq!(names, expected.iter().collect::<Vec<_>>(), "{listing:?}");
}

#[tokio::test]
async fn traverses_empty_intermediate_pages_and_stops_at_empty_cursor() {
    for listing in Listing::ALL {
        let server = server().await;
        mount_page(
            &server,
            listing,
            None,
            "result",
            listing.page(vec![listing.item(0)], "two/+=="),
        )
        .await;
        mount_page(
            &server,
            listing,
            Some("two/+=="),
            "result",
            listing.page(vec![], "three"),
        )
        .await;
        mount_page(
            &server,
            listing,
            Some("three"),
            "result",
            listing.page(vec![listing.item(1)], ""),
        )
        .await;
        assert_items(listing, &server, 2).await;
    }
}

#[tokio::test]
async fn truncates_the_combined_pages_to_five_hundred_items() {
    for listing in Listing::ALL {
        let server = server().await;
        mount_page(
            &server,
            listing,
            None,
            "result",
            listing.page((0..499).map(|i| listing.item(i)).collect(), "overflow"),
        )
        .await;
        mount_page(
            &server,
            listing,
            Some("overflow"),
            "result",
            listing.page(vec![listing.item(499), listing.item(500)], "must-not-fetch"),
        )
        .await;
        assert_items(listing, &server, 500).await;
    }
}

#[tokio::test]
async fn returns_the_listing_error_if_a_later_page_fails() {
    for listing in Listing::ALL {
        let server = server().await;
        mount_page(
            &server,
            listing,
            None,
            "result",
            listing.page(vec![listing.item(0)], "failure"),
        )
        .await;
        mount_page(
            &server,
            listing,
            Some("failure"),
            "error",
            json!({"code": -32601, "message": "later page failed"}),
        )
        .await;

        let url = server.uri();
        let error = listing
            .list(&url)
            .await
            .expect_err("a partial listing must fail");
        let (error_url, message) = match (listing, error) {
            (Listing::Tools, McpClientError::ListTools { url, message })
            | (Listing::Resources, McpClientError::ListResources { url, message })
            | (Listing::Templates, McpClientError::ListResourceTemplates { url, message })
            | (Listing::Prompts, McpClientError::ListPrompts { url, message }) => (url, message),
            (listing, error) => panic!("wrong error variant for {listing:?}: {error:?}"),
        };
        assert_eq!(error_url, url);
        assert!(message.contains("later page failed"), "{message}");
    }
}

#[tokio::test]
async fn stops_after_one_hundred_pages_and_returns_the_collected_items() {
    let listing = Listing::Tools;
    let server = server().await;
    let (rpc, _) = listing.protocol();
    Mock::given(method("POST"))
        .and(body_partial_json(json!({"method": rpc})))
        .respond_with(move |request: &Request| {
            let body: Value = serde_json::from_slice(&request.body).expect("valid MCP request");
            let index = body["params"]["cursor"]
                .as_str()
                .map_or(0, |cursor| cursor.parse().expect("numeric page cursor"));
            envelope(
                request,
                "result",
                &listing.page(vec![listing.item(index)], &(index + 1).to_string()),
            )
        })
        .expect(100)
        .mount(&server)
        .await;
    assert_items(listing, &server, 100).await;
}
