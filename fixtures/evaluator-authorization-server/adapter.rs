// The fixture derives a request-local principal only from the verified TLS peer.
mod test_namespace_grants {
    use std::collections::HashMap;

    use praxis_filter::{FilterAction, FilterError, FilterRegistry, HttpFilter, HttpFilterContext};
    use wanaku_types::authorization::ExternalAuthorization;

    const FILTER: &str = "test_namespace_grants";

    #[derive(serde::Deserialize)]
    #[serde(deny_unknown_fields)]
    struct Config {
        grants: HashMap<String, Vec<String>>,
    }

    struct NamespaceGrants(HashMap<String, ExternalAuthorization>);

    impl NamespaceGrants {
        fn from_config(config: &serde_yaml::Value) -> Result<Box<dyn HttpFilter>, FilterError> {
            let config: Config = praxis_filter::parse_filter_config(FILTER, config)?;
            let mut grants = HashMap::new();
            for (digest, namespaces) in config.grants {
                let principal = format!("test-mtls:{digest}");
                let authorization = ExternalAuthorization::new(&principal, namespaces)
                    .ok_or("invalid test namespace grants")?;
                grants.insert(digest, authorization);
            }
            Ok(Box::new(Self(grants)))
        }
    }

    #[async_trait::async_trait]
    impl HttpFilter for NamespaceGrants {
        fn name(&self) -> &'static str {
            FILTER
        }

        async fn on_request(
            &self,
            _ctx: &mut HttpFilterContext<'_>,
        ) -> Result<FilterAction, FilterError> {
            Ok(FilterAction::Continue)
        }

        fn runs_request_head(&self) -> bool {
            true
        }

        // Publish before the buffered body phase that runs authorization and capture.
        async fn on_request_head(
            &self,
            ctx: &mut HttpFilterContext<'_>,
        ) -> Result<FilterAction, FilterError> {
            if let Some(authorization) = ctx
                .peer_identity
                .as_ref()
                .and_then(|peer| self.0.get(&peer.hex_digest()))
            {
                ctx.extensions.insert(authorization.clone());
            }
            Ok(FilterAction::Continue)
        }
    }

    pub(super) fn register(registry: &mut FilterRegistry) {
        praxis_filter::register_filters!(
            @register registry,
            http "test_namespace_grants" => NamespaceGrants::from_config
        );
    }
}
