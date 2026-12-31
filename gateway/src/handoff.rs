use super::*;

const INLINE_CONTEXT_BYTES: u64 = 32 * 1024;

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub(super) struct Handoff {
    id: Uuid,
    agent_id: String,
    instance_id: String,
    epoch: String,
    title: String,
    project_id: String,
    context: Option<SavedContext>,
    destination: Option<String>,
    sent: bool,
    pub(super) paused: bool,
}

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
struct SavedContext {
    abs_path: String,
    relative_path: String,
    size: u64,
    local: bool,
}

impl Handoff {
    pub(super) fn finished(&self) -> bool {
        self.sent
    }

    fn status(&self) -> Value {
        let phase = if self.sent {
            "ready"
        } else if self.destination.is_some() {
            "sending"
        } else if self.context.is_some() {
            "creating"
        } else {
            "saving"
        };
        json!({"phase": phase, "agent_id": self.agent_id, "thread_id": self.destination})
    }
}

pub(super) fn is_method(method: &str) -> bool {
    matches!(method, "thread.handoff" | "thread.handoff.options")
}

fn failure(code: impl AsRef<str>) -> (StatusCode, Result<Value, Value>) {
    (StatusCode::CONFLICT, Err(json!({"code": code.as_ref()})))
}

impl Gateway {
    pub(super) fn thread_operation(&self, target: &str, source: &str) -> Arc<Mutex<()>> {
        let mut runtime = self
            .0
            .autopilot_runtime
            .lock()
            .unwrap_or_else(|error| error.into_inner());
        runtime
            .thread_operations
            .retain(|_, mutex| Arc::strong_count(mutex) > 1);
        runtime
            .thread_operations
            .entry(remote_thread_key(target, source))
            .or_default()
            .clone()
    }

    async fn store_handoff(
        &self,
        target: &str,
        source: &str,
        handoff: Handoff,
    ) -> Result<(), String> {
        let mut persisted = self.0.persisted.lock().await;
        let mut next = persisted.clone();
        if handoff.paused {
            next.autopilot.pause_for_handoff(target, source);
        }
        next.autopilot
            .handoffs
            .insert(remote_thread_key(target, source), handoff);
        save(&self.0.directory, &next).map_err(|error| {
            crate::report!("handoff state save failed: {error:#}");
            "HANDOFF_SAVE_FAILED".to_owned()
        })?;
        *persisted = next;
        Ok(())
    }

    pub(super) async fn handoff_rpc(
        &self,
        method: &str,
        target_id: Option<&str>,
        params: &Value,
    ) -> (StatusCode, Result<Value, Value>) {
        let Ok(target) = self.target(target_id) else {
            return failure("UNKNOWN_TARGET");
        };
        let Some(source) = valid_thread_id(&params["thread_id"]) else {
            return failure("INVALID_REQUEST");
        };
        let agent = valid_thread_id(&params["agent_id"]);
        if method == "thread.handoff" && agent.is_none() {
            return failure("INVALID_REQUEST");
        }
        let Ok(_operation) = self.thread_operation(&target.id, source).try_lock_owned() else {
            return (StatusCode::OK, Ok(json!({"phase":"waiting"})));
        };
        match self
            .advance_handoff(&target.id, source, agent, method)
            .await
        {
            Ok(value) => (StatusCode::OK, Ok(value)),
            Err(code) => failure(code),
        }
    }

    async fn advance_handoff(
        &self,
        target: &str,
        source: &str,
        agent: Option<&str>,
        method: &str,
    ) -> Result<Value, String> {
        let key = remote_thread_key(target, source);
        let existing = self
            .0
            .persisted
            .lock()
            .await
            .autopilot
            .handoffs
            .get(&key)
            .cloned();
        let options_only = method == "thread.handoff.options";

        if let Some(mut handoff) = existing.clone().filter(|_| !options_only) {
            if Some(handoff.agent_id.as_str()) != agent {
                return Err("HANDOFF_AGENT_ALREADY_SELECTED".into());
            }
            if !handoff.finished() {
                let info = self
                    .native_call(target, "instance.info", json!({}), None)
                    .await?;
                if info["instance_id"] != handoff.instance_id || info["epoch"] != handoff.epoch {
                    return Err("HANDOFF_ZED_RESTARTED".into());
                }
                self.advance_saved_handoff(target, source, &mut handoff)
                    .await?;
            }
            return Ok(handoff.status());
        }

        let info = self
            .native_call(target, "instance.info", json!({}), None)
            .await?;
        if !info["capabilities"].as_array().is_some_and(|capabilities| {
            capabilities
                .iter()
                .any(|capability| capability == "thread.handoff")
        }) {
            return Err("UNSUPPORTED_CAPABILITY".into());
        }
        let params = json!({"thread_id": source, "instance_id": info["instance_id"], "epoch": info["epoch"]});
        let mut options = match self
            .native_call(target, "thread.create.options", params.clone(), None)
            .await
        {
            Ok(options) => options,
            Err(code) if code == "THREAD_NOT_LOADED" => {
                self.native_call(target, "thread.open", params.clone(), None)
                    .await?;
                return Ok(json!({"phase":"loading"}));
            }
            Err(code) => return Err(code),
        };
        let source_options = options["source"].take();
        let old_agent = source_options["agent_id"].as_str();
        let agents = options["agents"]
            .as_array_mut()
            .ok_or("HANDOFF_INVALID_RESPONSE")?;
        if let Some(existing) = existing.as_ref() {
            agents.retain(|row| row["id"] == existing.agent_id);
            if agents.is_empty() {
                agents.push(json!({"id":existing.agent_id,"name":existing.agent_id}));
            }
        } else if let Some(old_agent) = old_agent {
            agents.retain(|row| row["id"] != old_agent);
        }
        if options_only {
            options["handoff"] = existing
                .as_ref()
                .map(Handoff::status)
                .unwrap_or(Value::Null);
            return Ok(options);
        }
        let agent = agent.ok_or("INVALID_REQUEST")?;
        if !agents.iter().any(|row| row["id"] == agent) {
            return Err("HANDOFF_AGENT_UNAVAILABLE".into());
        }
        let value = |key: &str| {
            info[key]
                .as_str()
                .map(str::to_owned)
                .ok_or("HANDOFF_INVALID_RESPONSE")
        };
        let project_id = source_options["project_id"]
            .as_str()
            .filter(|id| !id.is_empty())
            .ok_or("HANDOFF_PROJECT_UNAVAILABLE")?;
        let handoff = Handoff {
            id: Uuid::new_v4(),
            agent_id: agent.to_owned(),
            instance_id: value("instance_id")?,
            epoch: value("epoch")?,
            title: autopilot::handoff_title(
                source_options["title"].as_str().unwrap_or("Conversation"),
            ),
            project_id: project_id.to_owned(),
            context: None,
            destination: None,
            sent: false,
            paused: true,
        };
        self.store_handoff(target, source, handoff.clone()).await?;
        Ok(handoff.status())
    }

    async fn advance_saved_handoff(
        &self,
        target: &str,
        source: &str,
        handoff: &mut Handoff,
    ) -> Result<(), String> {
        let mut params = json!({"instance_id": handoff.instance_id, "epoch": handoff.epoch});
        let Some(context) = &handoff.context else {
            params["thread_id"] = json!(source);
            params["name"] = json!(format!("handoff-{}", handoff.id));
            params["handoff"] = json!(true);
            match self
                .native_call(target, "thread.context.save", params, None)
                .await
            {
                Ok(context) => {
                    handoff.context = Some(
                        serde_json::from_value(context).map_err(|_| "HANDOFF_INVALID_RESPONSE")?,
                    );
                    return self.store_handoff(target, source, handoff.clone()).await;
                }
                Err(code) if code == "BUSY" => return Ok(()),
                Err(code) if code == "THREAD_NOT_LOADED" => {
                    self.native_call(
                        target,
                        "thread.open",
                        json!({"thread_id":source,
                        "instance_id":handoff.instance_id,"epoch":handoff.epoch}),
                        None,
                    )
                    .await?;
                    return Ok(());
                }
                Err(code) => return Err(code),
            }
        };
        let Some(destination) = &handoff.destination else {
            params["title"] = json!(handoff.title);
            params["project_id"] = json!(handoff.project_id);
            params["agent_id"] = json!(handoff.agent_id);
            let request_id = format!("handoff-create:{}", handoff.id);
            let created = self
                .native_call(target, "thread.create", params, Some(&request_id))
                .await?;
            if created["outcome"] == "creating" {
                return Ok(());
            }
            let thread_id =
                valid_thread_id(&created["thread_id"]).ok_or("HANDOFF_INVALID_RESPONSE")?;
            handoff.destination = Some(thread_id.to_owned());
            return self.store_handoff(target, source, handoff.clone()).await;
        };
        params["thread_id"] = json!(destination);
        params["text"] = json!(format!(
            "Read the context file at {}, check the current workspace, and continue from where the previous agent stopped. For a long transcript, start with the index and the last relevant messages.",
            json!(context.abs_path),
        ));
        if context.local && context.size <= INLINE_CONTEXT_BYTES {
            params["handoff_path"] = json!(context.relative_path);
        }
        let request_id = format!("handoff-send:{}", handoff.id);
        let sent = self
            .native_call(target, "thread.handoff.send", params, Some(&request_id))
            .await?;
        if sent["outcome"] != "sent" && sent["outcome"] != "queued" {
            return Err("HANDOFF_INVALID_RESPONSE".into());
        }
        self.set_remote_thread(target, destination, true).await;
        handoff.sent = true;
        self.store_handoff(target, source, handoff.clone()).await
    }
}
