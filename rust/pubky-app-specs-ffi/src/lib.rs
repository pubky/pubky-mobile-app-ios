//! Exposes pubky-app-specs write-object builders to Swift through UniFFI.
//!
//! Mirrors the WASM `PubkySpecsBuilder`: every `create_*` that builds a JSON object returns the
//! validated, sanitized JSON to PUT plus its id, homeserver path and `pubky://` URL. `create_blob`
//! is the exception: a blob is raw bytes, so it returns only their metadata (id, path, URL, size and
//! the content hash the homeserver uses as ETag), and the bytes are PUT as they are. Add a `create_*`
//! here when a write feature needs it; the crate links the published `pubky-app-specs`, nothing is
//! copied.

uniffi::setup_scaffolding!();

mod composer;

use base64::Engine as _;
use pubky_app_specs::{
    blob_uri_builder, file_uri_builder, follow_uri_builder, mute_uri_builder, post_uri_builder,
    tag_uri_builder, user_uri_builder,
    traits::{HasIdPath, HasPath, HashId, TimestampId, Validatable},
    ParsedUri, PubkyAppBlob, PubkyAppFile, PubkyAppFollow, PubkyAppMute, PubkyAppPost,
    PubkyAppPostEmbed, PubkyAppPostKind, PubkyAppTag, PubkyAppUser, PubkyAppUserLink, PubkyId, VALIDATION_LIMITS,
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

/// `profile.json` as the web writes it: the specs field order, absent optional fields left out
/// instead of written as `null` (serde would write `PubkyAppUser`'s `None`s as `null`).
#[derive(serde::Serialize)]
struct ProfileJson<'a> {
    name: &'a str,
    #[serde(skip_serializing_if = "Option::is_none")]
    bio: Option<&'a String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    image: Option<&'a String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    links: Option<&'a Vec<PubkyAppUserLink>>,
    #[serde(skip_serializing_if = "Option::is_none")]
    status: Option<&'a String>,
}

impl<'a> From<&'a PubkyAppUser> for ProfileJson<'a> {
    fn from(user: &'a PubkyAppUser) -> Self {
        // Exhaustive on purpose: a field added in a specs bump breaks the build instead of being dropped.
        let PubkyAppUser { name, bio, image, links, status } = user;
        ProfileJson {
            name,
            bio: bio.as_ref(),
            image: image.as_ref(),
            links: links.as_ref(),
            status: status.as_ref(),
        }
    }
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

/// The post a repost points at (web `PubkyAppPostEmbed`): its `pubky://…/posts/<id>` URI and its kind.
#[derive(Debug, Clone, uniffi::Record)]
pub struct SpecsPostEmbed {
    pub uri: String,
    pub kind: String,
}

fn post_kind(kind: &str) -> Result<PubkyAppPostKind, SpecsError> {
    PubkyAppPostKind::from_str(kind).map_err(|e| SpecsError::Validation { message: e.to_string() })
}

/// `/pub/pubky.app/posts/<timestamp id>`; `kind` is one of short|long|image|video|link|file|collection.
/// `embed` makes it a repost; with an embed the content may be empty.
#[uniffi::export]
pub fn create_post(
    author: String,
    content: String,
    kind: String,
    parent: Option<String>,
    embed: Option<SpecsPostEmbed>,
    attachments: Option<Vec<String>>,
) -> Result<SpecsObject, SpecsError> {
    PubkyId::try_from(author.as_str())?;
    let kind = post_kind(&kind)?;
    let embed = match embed {
        Some(embed) => Some(PubkyAppPostEmbed { kind: post_kind(&embed.kind)?, uri: embed.uri }),
        None => None,
    };
    let post = PubkyAppPost::new(content, kind, parent, embed, attachments);
    let id = post.create_id();
    post.validate(Some(&id))?;
    Ok(SpecsObject {
        path: PubkyAppPost::create_path(&id),
        url: post_uri_builder(author, id.clone()),
        json: to_json(&post)?,
        id,
    })
}

/// A blob ready to upload: `id` is the pubky-app-specs id of `data` (Crockford base32 of the first 16
/// bytes of BLAKE3), `content_hash` is standard base64 of the full 32-byte BLAKE3, which is what the
/// homeserver returns as the (quoted) ETag.
#[derive(Debug, Clone, uniffi::Record)]
pub struct SpecsBlob {
    pub id: String,
    pub path: String,
    pub url: String,
    pub size: u64,
    pub content_hash: String,
}

/// `/pub/pubky.app/blobs/<id>`: web `createBlob`. Rejects empty and > 100 MB (specs `validate`).
#[uniffi::export]
pub fn create_blob(author: String, data: Vec<u8>) -> Result<SpecsBlob, SpecsError> {
    PubkyId::try_from(author.as_str())?;
    let size = data.len() as u64;
    let content_hash = base64::engine::general_purpose::STANDARD.encode(blake3::hash(&data).as_bytes());
    let blob = PubkyAppBlob::new(data);
    let id = blob.create_id();
    blob.validate(Some(&id))?;
    Ok(SpecsBlob {
        path: PubkyAppBlob::create_path(&id),
        url: blob_uri_builder(author, id.clone()),
        id,
        size,
        content_hash,
    })
}

/// `/pub/pubky.app/files/<timestamp id>`: web `createFile(name, src, content_type, size)`.
#[uniffi::export]
pub fn create_file(
    author: String,
    name: String,
    src: String,
    content_type: String,
    size: u64,
) -> Result<SpecsObject, SpecsError> {
    PubkyId::try_from(author.as_str())?;
    let size = usize::try_from(size).map_err(|_| SpecsError::Validation {
        message: "Validation Error: File size exceeds maximum limit of 100MB".into(),
    })?;
    let file = PubkyAppFile::new(name, src, content_type, size);
    let id = file.create_id();
    file.validate(Some(&id))?;
    Ok(SpecsObject {
        path: PubkyAppFile::create_path(&id),
        url: file_uri_builder(author, id.clone()),
        json: to_json(&file)?,
        id,
    })
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct SpecsUserLink {
    pub title: String,
    pub url: String,
}

/// `/pub/pubky.app/profile.json`: web `createUser`. `id` is empty (the profile has no id).
#[uniffi::export]
pub fn create_user(
    author: String,
    name: String,
    bio: Option<String>,
    image: Option<String>,
    links: Option<Vec<SpecsUserLink>>,
    status: Option<String>,
) -> Result<SpecsObject, SpecsError> {
    PubkyId::try_from(author.as_str())?;
    let links = links.map(|links| {
        links
            .into_iter()
            .map(|link| PubkyAppUserLink { title: link.title, url: link.url })
            .collect()
    });
    let user = PubkyAppUser::new(name, bio, image, links, status);
    user.validate(None)?;
    Ok(SpecsObject {
        id: String::new(),
        path: PubkyAppUser::create_path(),
        url: user_uri_builder(author),
        json: to_json(&ProfileJson::from(&user))?,
    })
}

/// `pubky://<author>/pub/pubky.app/blobs/<blob_id>`.
#[uniffi::export]
pub fn blob_uri(author: String, blob_id: String) -> String {
    blob_uri_builder(author, blob_id)
}

/// `pubky://<author>/pub/pubky.app/files/<file_id>`.
#[uniffi::export]
pub fn file_uri(author: String, file_id: String) -> String {
    file_uri_builder(author, file_id)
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

#[cfg(test)]
mod media_tests {
    use super::*;

    const AUTHOR: &str = "h3trkwbj8p4df99xid7tq955eu6s54zhgh5yrigmttz3soz5g7cy";

    #[test]
    fn create_blob_matches_the_homeserver_etag_and_the_specs_id() {
        // A 12-byte JPEG header: the vector the homeserver spike stored and returned as the ETag.
        let data = vec![0xFF, 0xD8, 0xFF, 0xE0, 0x00, 0x10, 0x4A, 0x46, 0x49, 0x46, 0x00, 0x01];
        let blob = create_blob(AUTHOR.into(), data).unwrap();
        assert_eq!(blob.id, "F9YN1FRPBR0WHXM88VKZAQ49ER");
        assert_eq!(blob.content_hash, "en1QvxZeAcj2iEbn9VyJdl+DBW6rpwZ7xctPG3hDwqA=");
        assert_eq!(blob.size, 12);
        assert_eq!(blob.path, "/pub/pubky.app/blobs/F9YN1FRPBR0WHXM88VKZAQ49ER");
        assert_eq!(blob.url, format!("pubky://{AUTHOR}/pub/pubky.app/blobs/F9YN1FRPBR0WHXM88VKZAQ49ER"));
    }

    #[test]
    fn create_blob_uses_the_specs_crate_id() {
        let blob = create_blob(AUTHOR.into(), vec![1, 2]).unwrap();
        assert_eq!(blob.id, "PZBQ010FF079VVZPQG1RNFN6DR", "the specs crate's own test vector");
        assert_eq!(blob.id, PubkyAppBlob::new(vec![1, 2]).create_id());
        assert_eq!(blob.content_hash, "t9dwBA94Dp3v9rwDir6mbhCLiNCY0W0kzXSG62cQYLI=");
    }

    #[test]
    fn create_blob_rejects_empty_data_and_a_bad_author() {
        assert!(create_blob(AUTHOR.into(), vec![]).is_err());
        assert!(create_blob("not-a-pubky".into(), vec![1, 2]).is_err());
    }

    #[test]
    fn create_file_builds_the_record_the_web_writes() {
        let src = blob_uri(AUTHOR.into(), "F9YN1FRPBR0WHXM88VKZAQ49ER".into());
        let file = create_file(AUTHOR.into(), "photo.jpg".into(), src.clone(), "image/jpeg".into(), 12).unwrap();
        assert_eq!(file.id.len(), 13);
        assert_eq!(file.path, format!("/pub/pubky.app/files/{}", file.id));
        assert_eq!(file.url, file_uri(AUTHOR.into(), file.id.clone()));
        let json: serde_json::Value = serde_json::from_str(&file.json).unwrap();
        assert_eq!(json["name"], "photo.jpg");
        assert_eq!(json["src"], src);
        assert_eq!(json["content_type"], "image/jpeg");
        assert_eq!(json["size"], 12);
        assert!(json["created_at"].is_i64());
    }

    #[test]
    fn create_file_rejects_heic_a_zero_size_and_a_bad_author() {
        let src = blob_uri(AUTHOR.into(), "F9YN1FRPBR0WHXM88VKZAQ49ER".into());
        assert!(create_file(AUTHOR.into(), "a.heic".into(), src.clone(), "image/heic".into(), 12).is_err());
        assert!(create_file(AUTHOR.into(), "a.jpg".into(), src.clone(), "image/jpeg".into(), 0).is_err());
        assert!(create_file("not-a-pubky".into(), "a.jpg".into(), src, "image/jpeg".into(), 12).is_err());
    }

    #[test]
    fn create_user_writes_profile_json_with_the_image() {
        let image = file_uri(AUTHOR.into(), "0035Q4D3H1SF0".into());
        let links = vec![SpecsUserLink { title: "web".into(), url: "https://pubky.app/".into() }];
        let user = create_user(AUTHOR.into(), "Alice".into(), Some("bio".into()), Some(image.clone()), Some(links), None).unwrap();
        assert_eq!(user.id, "");
        assert_eq!(user.path, "/pub/pubky.app/profile.json");
        assert_eq!(user.url, format!("pubky://{AUTHOR}/pub/pubky.app/profile.json"));
        let json: serde_json::Value = serde_json::from_str(&user.json).unwrap();
        assert_eq!(json["name"], "Alice");
        assert_eq!(json["image"], image);
        assert_eq!(json["links"][0]["url"], "https://pubky.app/", "already in the form specs sanitizes to");
        assert!(create_user("not-a-pubky".into(), "Alice".into(), None, None, None, None).is_err());
    }

    #[test]
    fn create_user_leaves_out_absent_fields() {
        let user = create_user(AUTHOR.into(), "Alice".into(), None, None, None, None).unwrap();
        assert_eq!(user.json, r#"{"name":"Alice"}"#);

        let full = create_user(AUTHOR.into(), "Alice".into(), Some("bio".into()), None, None, Some("away".into())).unwrap();
        assert_eq!(full.json, r#"{"name":"Alice","bio":"bio","status":"away"}"#, "specs field order");
    }
}

#[cfg(test)]
mod post_tests {
    use super::*;

    const AUTHOR: &str = "h3trkwbj8p4df99xid7tq955eu6s54zhgh5yrigmttz3soz5g7cy";

    #[test]
    fn create_post_with_an_embed_is_a_repost() {
        let original = post_uri(AUTHOR.into(), "0034A0X7NJ52G".into());
        let embed = || Some(SpecsPostEmbed { uri: original.clone(), kind: "short".into() });
        let plain = create_post(AUTHOR.into(), "".into(), "short".into(), None, embed(), None).unwrap();
        let json: serde_json::Value = serde_json::from_str(&plain.json).unwrap();
        assert_eq!(json["content"], "");
        assert_eq!(json["embed"]["uri"], original);
        assert_eq!(json["embed"]["kind"], "short");

        let quote = create_post(AUTHOR.into(), " so true ".into(), "short".into(), None, embed(), None).unwrap();
        let json: serde_json::Value = serde_json::from_str(&quote.json).unwrap();
        assert_eq!(json["content"], "so true");
        assert_eq!(json["embed"]["uri"], original);

        assert!(create_post(AUTHOR.into(), "".into(), "short".into(), None, None, None).is_err(), "no content, no embed");
        let unknown = Some(SpecsPostEmbed { uri: original.clone(), kind: "nope".into() });
        assert!(create_post(AUTHOR.into(), "".into(), "short".into(), None, unknown, None).is_err());
    }
}
