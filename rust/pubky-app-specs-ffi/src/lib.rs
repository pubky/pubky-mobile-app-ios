//! Exposes pubky-app-specs write-object builders to Swift through UniFFI.
//!
//! Mirrors the WASM `PubkySpecsBuilder`: every `create_*` returns the validated, sanitized JSON to
//! PUT plus its id, homeserver path and `pubky://` URL. Add a `create_*` here when a write
//! feature needs it; the crate links the published `pubky-app-specs`, nothing is copied.

uniffi::setup_scaffolding!();

use pubky_app_specs::{
    follow_uri_builder, mute_uri_builder, post_uri_builder, tag_uri_builder, user_uri_builder,
    traits::{HasIdPath, HashId, TimestampId, Validatable},
    ParsedUri, PubkyAppFollow, PubkyAppMute, PubkyAppPost, PubkyAppPostKind, PubkyAppTag, PubkyId,
    VALIDATION_LIMITS,
};
use std::str::FromStr;

#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum SpecsError {
    #[error("Validation error: {message}")]
    Validation { message: String },
}

impl From<String> for SpecsError {
    fn from(message: String) -> Self {
        SpecsError::Validation { message }
    }
}

/// A write-ready object: `json` goes into the PUT body at `path` on the author's homeserver.
#[derive(Debug, Clone, uniffi::Record)]
pub struct SpecsObject {
    pub id: String,
    pub path: String,
    pub url: String,
    pub json: String,
}

fn to_json<T: serde::Serialize>(value: &T) -> Result<String, SpecsError> {
    serde_json::to_string(value).map_err(|e| SpecsError::Validation { message: e.to_string() })
}

/// `/pub/pubky.app/follows/<followee>`.
#[uniffi::export]
pub fn create_follow(author: String, followee: String) -> Result<SpecsObject, SpecsError> {
    PubkyId::try_from(author.as_str())?;
    let followee_id = PubkyId::try_from(followee.as_str())?;
    let follow = PubkyAppFollow::new();
    follow.validate(Some(followee_id.as_ref()))?;
    Ok(SpecsObject {
        id: followee_id.to_string(),
        path: PubkyAppFollow::create_path(followee_id.as_ref()),
        url: follow_uri_builder(author, followee_id.to_string()),
        json: to_json(&follow)?,
    })
}

/// `/pub/pubky.app/mutes/<mutee>`.
#[uniffi::export]
pub fn create_mute(author: String, mutee: String) -> Result<SpecsObject, SpecsError> {
    PubkyId::try_from(author.as_str())?;
    let mutee_id = PubkyId::try_from(mutee.as_str())?;
    let mute = PubkyAppMute::new();
    mute.validate(Some(mutee_id.as_ref()))?;
    Ok(SpecsObject {
        id: mutee_id.to_string(),
        path: PubkyAppMute::create_path(mutee_id.as_ref()),
        url: mute_uri_builder(author, mutee_id.to_string()),
        json: to_json(&mute)?,
    })
}

/// `pubky://<user>/pub/pubky.app/profile.json`: the URI a profile tag points at.
#[uniffi::export]
pub fn user_uri(user_id: String) -> String {
    user_uri_builder(user_id)
}

/// `pubky://<author>/pub/pubky.app/posts/<id>`: the URI a post tag points at.
#[uniffi::export]
pub fn post_uri(author: String, post_id: String) -> String {
    post_uri_builder(author, post_id)
}

/// `/pub/pubky.app/tags/<hash(uri + label)>`.
#[uniffi::export]
pub fn create_tag(author: String, uri: String, label: String) -> Result<SpecsObject, SpecsError> {
    PubkyId::try_from(author.as_str())?;
    let tag = PubkyAppTag::new(uri, label).sanitize();
    let id = tag.create_id();
    tag.validate(Some(&id))?;
    Ok(SpecsObject {
        path: PubkyAppTag::create_path(&id),
        url: tag_uri_builder(author, id.clone()),
        json: to_json(&tag)?,
        id,
    })
}

/// `/pub/pubky.app/posts/<timestamp id>`; `kind` is one of short|long|image|video|link|file|collection.
#[uniffi::export]
pub fn create_post(
    author: String,
    content: String,
    kind: String,
    parent: Option<String>,
    attachments: Option<Vec<String>>,
) -> Result<SpecsObject, SpecsError> {
    PubkyId::try_from(author.as_str())?;
    let kind = PubkyAppPostKind::from_str(&kind).map_err(|e| SpecsError::Validation { message: e.to_string() })?;
    let post = PubkyAppPost::new(content, kind, parent, None, attachments);
    let id = post.create_id();
    post.validate(Some(&id))?;
    Ok(SpecsObject {
        path: PubkyAppPost::create_path(&id),
        url: post_uri_builder(author, id.clone()),
        json: to_json(&post)?,
        id,
    })
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct ParsedPubkyUri {
    pub user_id: String,
    pub resource: String,
    pub resource_id: Option<String>,
}

/// Splits a `pubky://` URI into owner, resource kind and id.
#[uniffi::export]
pub fn parse_uri(uri: String) -> Result<ParsedPubkyUri, SpecsError> {
    let parsed = ParsedUri::try_from(uri.as_str())?;
    Ok(ParsedPubkyUri {
        user_id: parsed.user_id.to_string(),
        resource: parsed.resource.to_string(),
        resource_id: parsed.resource.id(),
    })
}

/// The crate's validation limits as JSON (same content as the npm `validationLimits.json`).
#[uniffi::export]
pub fn validation_limits_json() -> String {
    serde_json::to_string(&VALIDATION_LIMITS).unwrap_or_else(|_| "{}".to_string())
}
