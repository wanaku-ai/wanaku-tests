// These grants come from the test listener configuration, never from request input.
mod test_namespace_grants {
    use praxis_filter::{FilterAction, FilterError, FilterRegistry, HttpFilter, HttpFilterContext};
    use wanaku_types::authorization::ExternalAuthorization;

    const FILTER: &str = "test_namespace_grants";

    #[derive(serde::Deserialize)]
    #[serde(deny_unknown_fields)]
    struct Config {
        principal: String,
        namespaces: Vec<String>,
    }

    struct NamespaceGrants(ExternalAuthorization);

    impl NamespaceGrants {
        fn from_config(config: &serde_yaml::Value) -> Result<Box<dyn HttpFilter>, FilterError> {
            let config: Config = praxis_filter::parse_filter_config(FILTER, config)?;
            let authorization = ExternalAuthorization::new(&config.principal, config.namespaces)
                .ok_or("invalid test namespace grants")?;
            Ok(Box::new(Self(authorization)))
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

        async fn on_request_head(
            &self,
            ctx: &mut HttpFilterContext<'_>,
        ) -> Result<FilterAction, FilterError> {
            ctx.extensions.insert(self.0.clone());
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
