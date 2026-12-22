//! Exposes the 0.x (`/pub/pubky.app/`) write-object builders and URI helpers to Swift through UniFFI.
//!
//! Mirrors the WASM `PubkySpecsBuilder`: every `create_*` that builds a JSON object returns the
//! validated, sanitized JSON to PUT plus its id, homeserver path and `pubky://` URL. `create_blob`
//! is the exception: a blob is raw bytes, so it returns only their metadata (id, path, URL, size and
//! the content hash the homeserver uses as ETag), and the bytes are PUT as they are.
//!
//! The 0.x model is `pubky_social_specs::legacy_v0`: the pubky-app-specs 0.8.1 source frozen inside the published
//! pubky-social-specs, nothing copied here. Its one difference from the 0.8.1 crate is `PubkyId`, shared with v1: it
//! checks the z-base32 spelling (canonical final character) and not the Ed25519 curve, where 0.8.1 on native checked
//! the curve and rewrote a respelled key to its canonical form. The app writes v1 (src/social_v1.rs); production still
//! calls `parse_uri`, `file_uri`, `blob_uri`, `post_uri`, `user_uri`, `create_tag` and `validation_limits_json` for
//! 0.x data (legacy file deletion, cross-epoch untag, legacy blob paths, limit fallback). The other builders here serve
//! the Swift contract and fixture tests that make 0.x records.

uniffi::setup_scaffolding!();

mod platform;
mod auth;
mod composer;
mod network;
mod public_read;
mod route_report;
mod social_v1;
mod social_v1_engine;
mod social_v1_migrate;
// Test-only entry points, absent from every shipped library: this crate's unit tests, or an Android build with the
// off-by-default `android-test-hooks` feature (never an iOS or host build, feature or not). See the module's docs.
#[cfg(any(test, all(target_os = "android", feature = "android-test-hooks")))]
mod test_hooks;
#[cfg(any(test, target_os = "android"))]
mod relay_tls;

use base64::Engine as _;
use pubky_social_specs::legacy_v0::{
    blob_uri_builder, file_uri_builder, follow_uri_builder, mute_uri_builder, post_uri_builder,
    tag_uri_builder, user_uri_builder,
    traits::{HasIdPath, HasPath, HashId, TimestampId, Validatable},
    ParsedUri, PubkyAppBlob, PubkyAppFile, PubkyAppFollow, PubkyAppMute, PubkyAppPost,
    PubkyAppPostEmbed, PubkyAppPostKind, PubkyAppTag, PubkyAppUser, PubkyAppUserLink, PubkyId, VALIDATION_LIMITS,
};
use pubky_social_specs::legacy_v0::{
    bookmark_uri_builder, feed_uri_builder, PubkyAppBookmark, PubkyAppCollectionContent,
    PubkyAppCollectionLayout, PubkyAppFeed, PubkyAppFeedConfig, PubkyAppFeedLayout,
    PubkyAppFeedReach, PubkyAppFeedSort,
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

/// `/pub/pubky.app/bookmarks/<hash(uri)>`: web `createBookmark(uri)`. The id hashes `uri`, so the same call rebuilds
/// the URL to DELETE.
#[uniffi::export]
pub fn create_bookmark(author: String, uri: String) -> Result<SpecsObject, SpecsError> {
    PubkyId::try_from(author.as_str())?;
    let bookmark = PubkyAppBookmark::new(uri);
    let id = bookmark.create_id();
    bookmark.validate(Some(&id))?;
    Ok(SpecsObject {
        path: PubkyAppBookmark::create_path(&id),
        url: bookmark_uri_builder(author, id.clone()),
        json: to_json(&bookmark)?,
        id,
    })
}

/// A saved feed's filters (specs `PubkyAppFeedConfig`), as raw values: reach, layout and sort as specs spells them,
/// `content` a post kind or none.
#[derive(Debug, Clone, uniffi::Record)]
pub struct SpecsFeedConfig {
    pub tags: Option<Vec<String>>,
    pub domain_tags: Option<Vec<String>>,
    pub reach: String,
    pub layout: String,
    pub sort: String,
    pub content: Option<String>,
}

/// `/pub/pubky.app/feeds/<hash(config)>`: web `createFeed`. The id hashes the config only: a new name or icon keeps it.
#[uniffi::export]
pub fn create_feed(
    author: String,
    name: String,
    icon: String,
    config: SpecsFeedConfig,
) -> Result<SpecsObject, SpecsError> {
    PubkyId::try_from(author.as_str())?;
    let config = PubkyAppFeedConfig {
        tags: config.tags,
        domain_tags: config.domain_tags,
        reach: PubkyAppFeedReach::from_str(&config.reach)?,
        layout: PubkyAppFeedLayout::from_str(&config.layout)?,
        sort: PubkyAppFeedSort::from_str(&config.sort)?,
        content: config.content.as_deref().map(post_kind).transpose()?,
    };
    let feed = PubkyAppFeed::new(config, name, icon);
    let id = feed.create_id();
    feed.validate(Some(&id))?;
    Ok(SpecsObject {
        path: PubkyAppFeed::create_path(&id),
        url: feed_uri_builder(author, id.clone()),
        json: to_json(&feed)?,
        id,
    })
}

/// `pubky://<author>/pub/pubky.app/feeds/<feed_id>`.
#[uniffi::export]
pub fn feed_uri(author: String, feed_id: String) -> String {
    feed_uri_builder(author, feed_id)
}

/// The JSON envelope a collection post keeps in its `content`: `name, description, items, cover_image, layout`, absent
/// options left out.
fn collection_content(
    name: String,
    description: Option<String>,
    items: Vec<String>,
    cover_image: Option<String>,
    layout: Option<String>,
) -> Result<String, SpecsError> {
    let layout = layout.map(|layout| PubkyAppCollectionLayout::from_str(&layout)).transpose()?;
    to_json(&PubkyAppCollectionContent { name, description, items, cover_image, layout })
}

/// `/pub/pubky.app/posts/<timestamp id>` of kind `collection`: web `createCollectionPost`. The envelope is serialized
/// here, then validated as a post.
#[uniffi::export]
pub fn create_collection_post(
    author: String,
    name: String,
    description: Option<String>,
    items: Vec<String>,
    cover_image: Option<String>,
    layout: Option<String>,
) -> Result<SpecsObject, SpecsError> {
    PubkyId::try_from(author.as_str())?;
    let content = collection_content(name, description, items, cover_image, layout)?;
    let post = PubkyAppPost::new(content, PubkyAppPostKind::Collection, None, None, None);
    let id = post.create_id();
    post.validate(Some(&id))?;
    Ok(SpecsObject {
        path: PubkyAppPost::create_path(&id),
        url: post_uri_builder(author, id.clone()),
        json: to_json(&post)?,
        id,
    })
}

/// An edit of one of the author's collections (web `PostNormalizer.toEdit` -> specs `editPost`): `post_json` is the post
/// as the homeserver has it; only its content changes, so the kind, `lock` and everything else stay, under the same id.
#[uniffi::export]
pub fn edit_collection_post(
    author: String,
    post_id: String,
    post_json: String,
    name: String,
    description: Option<String>,
    items: Vec<String>,
    cover_image: Option<String>,
    layout: Option<String>,
) -> Result<SpecsObject, SpecsError> {
    PubkyId::try_from(author.as_str())?;
    let mut post: PubkyAppPost =
        serde_json::from_str(&post_json).map_err(|e| SpecsError::Validation { message: e.to_string() })?;
    if post.kind != PubkyAppPostKind::Collection {
        return Err(SpecsError::Validation { message: "Validation Error: not a collection post".into() });
    }
    post.content = collection_content(name, description, items, cover_image, layout)?;
    let post = post.sanitize();
    post.validate(Some(&post_id))?;
    Ok(SpecsObject {
        path: PubkyAppPost::create_path(&post_id),
        url: post_uri_builder(author, post_id.clone()),
        json: to_json(&post)?,
        id: post_id,
    })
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

#[cfg(test)]
mod library_tests {
    use super::*;
    use serde_json::{json, Value};

    const AUTHOR: &str = "h3trkwbj8p4df99xid7tq955eu6s54zhgh5yrigmttz3soz5g7cy";
    const POST_ID: &str = "0034A0X7NJ52G";
    const OTHER_POST_ID: &str = "0035Q4D3H1SF0";

    fn json_of(object: &SpecsObject) -> Value {
        serde_json::from_str(&object.json).unwrap()
    }

    fn item(id: &str) -> String {
        post_uri(AUTHOR.into(), id.into())
    }

    fn envelope_of(post: &SpecsObject) -> Value {
        serde_json::from_str(json_of(post)["content"].as_str().unwrap()).unwrap()
    }

    fn feed_config() -> SpecsFeedConfig {
        SpecsFeedConfig {
            tags: Some(vec!["bitcoin".into(), "pubky".into()]),
            domain_tags: None,
            reach: "all".into(),
            layout: "columns".into(),
            sort: "recent".into(),
            content: None,
        }
    }

    fn collection(name: &str, items: Vec<String>) -> Result<SpecsObject, SpecsError> {
        create_collection_post(AUTHOR.into(), name.into(), Some("".into()), items, None, Some("grid".into()))
    }

    #[test]
    fn create_bookmark_uses_the_specs_vector() {
        let uri = post_uri("user_id".into(), "post_id".into());
        let bookmark = create_bookmark(AUTHOR.into(), uri.clone()).unwrap();
        assert_eq!(bookmark.id, "2GN0JCHX9NYXPECQDS8KSMSE7M", "the specs crate's own test vector");
        assert_eq!(bookmark.path, "/pub/pubky.app/bookmarks/2GN0JCHX9NYXPECQDS8KSMSE7M");
        assert_eq!(bookmark.url, format!("pubky://{AUTHOR}/pub/pubky.app/bookmarks/2GN0JCHX9NYXPECQDS8KSMSE7M"));
        let json = json_of(&bookmark);
        assert_eq!(json["uri"], uri);
        assert!(json["created_at"].is_i64());

        let again = create_bookmark(AUTHOR.into(), uri).unwrap();
        assert_eq!(again.url, bookmark.url, "the same uri rebuilds the URL a DELETE needs");
    }

    #[test]
    fn create_bookmark_rejects_a_bad_uri_and_author() {
        assert!(create_bookmark(AUTHOR.into(), "not a uri".into()).is_err());
        assert!(create_bookmark("not-a-pubky".into(), item(POST_ID)).is_err());
    }

    #[test]
    fn create_feed_id_hashes_the_config_and_ignores_name_and_icon() {
        let feed = create_feed(AUTHOR.into(), "Mining".into(), "activity".into(), feed_config()).unwrap();
        let renamed = create_feed(AUTHOR.into(), "Mining news".into(), "pickaxe".into(), feed_config()).unwrap();
        assert_eq!(feed.id, renamed.id, "a new name or icon keeps the file");
        assert_eq!(feed.path, format!("/pub/pubky.app/feeds/{}", feed.id));
        assert_eq!(feed.url, feed_uri(AUTHOR.into(), feed.id.clone()));
        assert_eq!(feed.url, format!("pubky://{AUTHOR}/pub/pubky.app/feeds/{}", feed.id));

        let mut sorted = feed_config();
        sorted.sort = "popularity".into();
        assert_ne!(create_feed(AUTHOR.into(), "Mining".into(), "activity".into(), sorted).unwrap().id, feed.id);
        let mut shouted = feed_config();
        shouted.tags = Some(vec!["Bitcoin".into(), "PUBKY".into()]);
        assert_eq!(
            create_feed(AUTHOR.into(), "Mining".into(), "activity".into(), shouted).unwrap().id,
            feed.id,
            "the id hashes the sanitized tags"
        );
    }

    #[test]
    fn create_feed_writes_the_web_json() {
        let mut config = feed_config();
        config.tags = Some(vec![]);
        config.domain_tags = None;
        let feed = create_feed(AUTHOR.into(), "  Mining  ".into(), " Activity ".into(), config).unwrap();
        let json = json_of(&feed);
        assert_eq!(json["name"], "Mining");
        assert_eq!(json["icon"], "activity");
        assert_eq!(json["feed"]["tags"], json!([]), "an empty list is kept");
        assert!(json["feed"].get("domain_tags").is_none(), "domain tags are left out when there are none");
        assert_eq!(json["feed"]["reach"], "all");
        assert_eq!(json["feed"]["layout"], "columns");
        assert_eq!(json["feed"]["sort"], "recent");
        assert!(json["feed"]["content"].is_null());
        assert!(json["created_at"].is_i64());

        let mut tagged = feed_config();
        tagged.domain_tags = Some(vec!["Pubky".into(), "bitcoin".into()]);
        tagged.reach = "wot".into();
        tagged.content = Some("image".into());
        let tagged = create_feed(AUTHOR.into(), "Tagged".into(), "tags".into(), tagged).unwrap();
        let json = json_of(&tagged);
        assert_eq!(json["feed"]["domain_tags"], json!(["pubky", "bitcoin"]), "sanitized, in the order given");
        assert_eq!(json["feed"]["reach"], "wot");
        assert_eq!(json["feed"]["content"], "image");
    }

    #[test]
    fn create_feed_accepts_cards_and_rejects_unknown_values() {
        let make = |change: &dyn Fn(&mut SpecsFeedConfig)| {
            let mut config = feed_config();
            change(&mut config);
            create_feed(AUTHOR.into(), "Mining".into(), "activity".into(), config)
        };
        let cards = make(&|c| c.layout = "cards".into()).unwrap();
        assert_eq!(json_of(&cards)["feed"]["layout"], "cards", "new in specs 0.8.1");
        for layout in ["columns", "wide", "visual", "list"] {
            assert!(make(&|c| c.layout = layout.into()).is_ok(), "{layout}");
        }
        for reach in ["following", "followers", "friends", "all", "wot", "me"] {
            assert!(make(&|c| c.reach = reach.into()).is_ok(), "{reach}");
        }

        assert!(make(&|c| c.reach = "galaxy".into()).is_err());
        assert!(make(&|c| c.layout = "grid".into()).is_err());
        assert!(make(&|c| c.sort = "random".into()).is_err());
        assert!(make(&|c| c.content = Some("nope".into())).is_err());
        assert!(make(&|c| c.tags = Some((1..=6).map(|n| format!("tag{n}")).collect())).is_err(), "six tags");
        assert!(make(&|c| c.domain_tags = Some((1..=6).map(|n| format!("tag{n}")).collect())).is_err());
        assert!(create_feed(AUTHOR.into(), "   ".into(), "activity".into(), feed_config()).is_err(), "empty name");
        assert!(create_feed(AUTHOR.into(), "Mining".into(), "Bad Icon".into(), feed_config()).is_err());
        assert!(create_feed(AUTHOR.into(), "Mining".into(), "".into(), feed_config()).is_err());
        assert!(create_feed("not-a-pubky".into(), "Mining".into(), "activity".into(), feed_config()).is_err());
    }

    #[test]
    fn create_collection_post_builds_the_envelope() {
        let first = item(POST_ID);
        let second = item(OTHER_POST_ID);
        let post = collection("Reading list", vec![first.clone(), second.clone()]).unwrap();
        assert_eq!(post.id.len(), 13);
        assert_eq!(post.path, format!("/pub/pubky.app/posts/{}", post.id));
        assert_eq!(post.url, post_uri(AUTHOR.into(), post.id.clone()));
        let json = json_of(&post);
        assert_eq!(json["kind"], "collection");
        assert!(json["parent"].is_null());
        assert!(json["embed"].is_null());
        assert!(json["attachments"].is_null());
        assert_eq!(
            json["content"],
            format!(r#"{{"name":"Reading list","description":"","items":["{first}","{second}"],"layout":"grid"}}"#),
            "name, description, items, layout, with no cover_image"
        );

        let covered = create_collection_post(
            AUTHOR.into(),
            "Covered".into(),
            Some("About".into()),
            vec![],
            Some(format!("pubky://{AUTHOR}/pub/pubky.app/files/0035Q4D3H1SF1")),
            Some("visual".into()),
        )
        .unwrap();
        let content = json_of(&covered)["content"].as_str().unwrap().to_string();
        assert_eq!(
            content,
            format!(r#"{{"name":"Covered","description":"About","items":[],"cover_image":"pubky://{AUTHOR}/pub/pubky.app/files/0035Q4D3H1SF1","layout":"visual"}}"#)
        );
    }

    #[test]
    fn create_collection_post_rejects_what_specs_rejects() {
        assert!(collection("   ", vec![]).is_err(), "blank name");
        assert!(collection(&"n".repeat(101), vec![]).is_err(), "name over 100");
        assert!(collection("Many", vec![item(POST_ID); 101]).is_err(), "101 items");
        assert!(collection("Many", vec![item(POST_ID); 100]).is_ok(), "100 items");
        assert!(collection("Bad item", vec![format!("pubky://{AUTHOR}/pub/pubky.app/follows/{AUTHOR}")]).is_err(), "not a post URI");
        assert!(collection("Bad item", vec!["https://pubky.app/".into()]).is_err());
        let layout = |layout: &str| create_collection_post(AUTHOR.into(), "L".into(), None, vec![], None, Some(layout.into()));
        assert!(layout("grid2").is_err());
        for good in ["grid", "list", "visual"] {
            assert!(layout(good).is_ok(), "{good}");
        }
        assert!(create_collection_post(AUTHOR.into(), "L".into(), Some("d".repeat(501)), vec![], None, None).is_err());
        assert!(create_collection_post("not-a-pubky".into(), "L".into(), None, vec![], None, None).is_err());
    }

    #[test]
    fn edit_collection_post_keeps_the_id_kind_and_lock() {
        let created = collection("Reading list", vec![item(POST_ID)]).unwrap();
        let lock = format!("pubky://{AUTHOR}/pub/lock/1");
        let mut stored = json_of(&created);
        stored["lock"] = json!(lock);

        let items = vec![item(OTHER_POST_ID), item(POST_ID)];
        let edited = edit_collection_post(
            AUTHOR.into(),
            created.id.clone(),
            stored.to_string(),
            "Reading list".into(),
            Some("".into()),
            items.clone(),
            None,
            Some("grid".into()),
        )
        .unwrap();
        assert_eq!(edited.id, created.id);
        assert_eq!(edited.path, created.path);
        assert_eq!(edited.url, created.url);
        let json = json_of(&edited);
        assert_eq!(json["kind"], "collection");
        assert_eq!(json["lock"], lock, "the lock stays");
        assert_eq!(envelope_of(&edited)["items"], json!(items));
        assert_eq!(envelope_of(&edited)["name"], "Reading list");

        // A post as another client wrote it: no `lock`, and the optional keys absent instead of null.
        let bare = json!({ "content": json_of(&created)["content"], "kind": "collection" });
        let edited = edit_collection_post(
            AUTHOR.into(),
            created.id.clone(),
            bare.to_string(),
            "Renamed".into(),
            Some("".into()),
            vec![],
            None,
            Some("list".into()),
        )
        .unwrap();
        assert!(json_of(&edited).get("lock").is_none());
        assert_eq!(envelope_of(&edited)["name"], "Renamed");
        assert_eq!(envelope_of(&edited)["layout"], "list");
    }

    #[test]
    fn edit_collection_post_refuses_a_non_collection_and_a_bad_id() {
        let created = collection("Reading list", vec![]).unwrap();
        let edit = |id: &str, post_json: &str| {
            edit_collection_post(AUTHOR.into(), id.into(), post_json.into(), "Name".into(), None, vec![], None, None)
        };
        assert!(edit(&created.id, &created.json).is_ok());

        let short = create_post(AUTHOR.into(), "hello".into(), "short".into(), None, None, None).unwrap();
        assert!(edit(&short.id, &short.json).is_err(), "a short post is not a collection");
        assert!(edit("not-an-id", &created.json).is_err(), "a bad id");
        assert!(edit("0000000000000", &created.json).is_err(), "an id from before 2024");
        assert!(edit(&created.id, "not json").is_err());
        assert!(
            edit_collection_post("not-a-pubky".into(), created.id.clone(), created.json.clone(), "Name".into(), None, vec![], None, None)
                .is_err()
        );
        assert!(
            edit_collection_post(AUTHOR.into(), created.id.clone(), created.json.clone(), "  ".into(), None, vec![], None, None).is_err(),
            "the new envelope is validated"
        );
    }
}

/// The 0.x helpers production still calls, pinned to what pubky-app-specs 0.8.1 returned (and the npm package, where
/// noted), now that they run on `pubky_social_specs::legacy_v0`.
#[cfg(test)]
mod legacy_reader_tests {
    use super::*;
    use crate::social_v1::{v1_create_follow, v1_file_uri, v1_post_uri};

    const AUTHOR: &str = "h3trkwbj8p4df99xid7tq955eu6s54zhgh5yrigmttz3soz5g7cy";
    const TARGET: &str = "ihgjy51fdnaingcp8rum1omfzd6p8bhm7usune41grd97dho5cwy";
    /// The same key as `AUTHOR` with one nonzero filler bit in the last character.
    const AUTHOR_RESPELLED: &str = "h3trkwbj8p4df99xid7tq955eu6s54zhgh5yrigmttz3soz5g7cb";
    /// Canonical z-base32 whose 32 bytes are not an Ed25519 point (a test fixture of the app's).
    const OFF_CURVE: &str = "o1gg96ewuojmopcjbz8895478wenhuj8okomrf4w6f97puo18t7o";

    fn json(object: &SpecsObject) -> serde_json::Value {
        serde_json::from_str(&object.json).unwrap()
    }

    #[test]
    fn create_tag_keeps_the_0x_ids_untag_deletes() {
        // `SocialWriteService.untag` deletes the 0.x tag of each legacy spelling of the target.
        let post = post_uri(TARGET.into(), "0035Q4D3H1SF0".into());
        assert_eq!(post, format!("pubky://{TARGET}/pub/pubky.app/posts/0035Q4D3H1SF0"));
        let tag = create_tag(AUTHOR.into(), post.clone(), "Pubky ".into()).unwrap();
        assert_eq!(tag.id, "8Q3MK6KBDZDWXGH4HD1MY10EC8", "the npm package's createTag(uri, 'Pubky ') id");
        assert_eq!(tag.path, "/pub/pubky.app/tags/8Q3MK6KBDZDWXGH4HD1MY10EC8");
        assert_eq!(tag.url, format!("pubky://{AUTHOR}/pub/pubky.app/tags/8Q3MK6KBDZDWXGH4HD1MY10EC8"));
        assert_eq!(json(&tag)["label"], "pubky");
        assert_eq!(json(&tag)["uri"], post);
        assert!(json(&tag)["created_at"].is_i64());

        let profile = user_uri(TARGET.into());
        assert_eq!(profile, format!("pubky://{TARGET}/pub/pubky.app/profile.json"));
        assert_eq!(create_tag(AUTHOR.into(), profile, "pubky".into()).unwrap().id, "NJ8GZAFS556AHAFRM58JRVXCJG");
        let v1_post = v1_post_uri(TARGET.into(), "0035Q4D3H1SF0".into());
        assert_eq!(create_tag(AUTHOR.into(), v1_post, "pubky".into()).unwrap().id, "07WQMR6FHXCQZJTGXT7GKYB2F0");

        assert!(create_tag(AUTHOR.into(), post.clone(), "a,b".into()).is_err(), "0.x label rules");
        assert!(create_tag(AUTHOR.into(), post, "x".repeat(21)).is_err());
        assert!(create_tag("not-a-pubky".into(), "https://example.com/".into(), "t".into()).is_err());
    }

    /// `FileDeletionService.isOwn`: parse, then rebuild the URI from the owner and the id and compare.
    fn is_own(uri: &str, blob: bool, owner: &str) -> bool {
        let Ok(parsed) = parse_uri(uri.into()) else { return false };
        let Some(id) = parsed.resource_id.filter(|id| !id.is_empty()) else { return false };
        if parsed.user_id != owner {
            return false;
        }
        if blob {
            parsed.resource == "blobs" && blob_uri(owner.into(), id) == uri
        } else {
            parsed.resource == "files" && file_uri(owner.into(), id) == uri
        }
    }

    #[test]
    fn legacy_file_and_blob_uris_are_owned_only_in_their_canonical_form() {
        let file = file_uri(AUTHOR.into(), "0035Q4D3H1SF0".into());
        let blob = blob_uri(AUTHOR.into(), "F9YN1FRPBR0WHXM88VKZAQ49ER".into());
        assert_eq!(file, format!("pubky://{AUTHOR}/pub/pubky.app/files/0035Q4D3H1SF0"));
        assert_eq!(blob, format!("pubky://{AUTHOR}/pub/pubky.app/blobs/F9YN1FRPBR0WHXM88VKZAQ49ER"));
        let parsed = parse_uri(file.clone()).unwrap();
        assert_eq!((parsed.user_id.as_str(), parsed.resource.as_str()), (AUTHOR, "files"));
        assert_eq!(parsed.resource_id.as_deref(), Some("0035Q4D3H1SF0"));

        assert!(is_own(&file, false, AUTHOR));
        assert!(is_own(&blob, true, AUTHOR));
        assert!(!is_own(&file, true, AUTHOR), "a record is not a blob");
        assert!(!is_own(&blob, false, AUTHOR), "and a blob is not a record");
        assert!(!is_own(&file_uri(TARGET.into(), "0035Q4D3H1SF0".into()), false, AUTHOR), "another account's");
        for spelling in [
            file.replace(AUTHOR, AUTHOR_RESPELLED),
            format!("{file}/"),
            format!("{file}/extra"),
            format!("{file}?x=1"),
            format!("{file}#f"),
            format!("pubky://{AUTHOR}//pub/pubky.app/files/0035Q4D3H1SF0"),
            format!("pubky://{AUTHOR}/pub/pubky.app/files/"),
            v1_file_uri(AUTHOR.into(), "abc.jpg".into()),
            "not a uri".into(),
            String::new(),
        ] {
            assert!(!is_own(&spelling, false, AUTHOR), "{spelling}");
            assert!(!is_own(&spelling.replace("/files/", "/blobs/"), true, AUTHOR), "{spelling}");
        }
    }

    #[test]
    fn validation_limits_json_is_the_0_8_1_json() {
        // `ComposeRules.specsLimit`'s 0.x fallback; byte for byte what pubky-app-specs 0.8.1 serialized.
        assert_eq!(
            validation_limits_json(),
            r#"{"maxBlobSizeBytes":104857600,"maxFileSizeBytes":104857600,"tagLabelMinLength":1,"tagLabelMaxLength":20,"tagInvalidChars":[",",":"," ","\t","\n","\r"],"userNameMinLength":3,"userNameMaxLength":50,"userBioMaxLength":160,"userImageUrlMaxLength":300,"userLinksMaxCount":5,"userLinkTitleMaxLength":100,"userLinkUrlMaxLength":300,"userStatusMaxLength":50,"postShortContentMaxLength":2000,"postLongContentMaxLength":50000,"postAttachmentsMaxCount":10,"postAttachmentUrlMaxLength":200,"postAllowedAttachmentProtocols":["pubky","http","https"],"collectionContentMaxLength":40000,"collectionNameMinLength":1,"collectionNameMaxLength":100,"collectionDescriptionMaxLength":500,"collectionItemsMaxCount":100,"fileNameMinLength":1,"fileNameMaxLength":255,"fileSrcMaxLength":1024,"feedTagsMaxCount":5,"feedIconMaxLength":50}"#
        );
    }

    #[test]
    fn legacy_pubky_ids_check_the_spelling_as_v1_does() {
        // pubky-app-specs 0.8.1 on native rewrote a respelled key to its canonical form and refused a key off the
        // curve. The frozen reader shares v1's `PubkyId`: the spelling is checked, the curve is not.
        assert!(create_follow(AUTHOR.into(), AUTHOR_RESPELLED.into()).is_err());
        assert!(v1_create_follow(AUTHOR.into(), AUTHOR_RESPELLED.into()).is_err());
        assert!(parse_uri(format!("pubky://{AUTHOR_RESPELLED}/pub/pubky.app/posts/0035Q4D3H1SF0")).is_err());
        let follow = create_follow(AUTHOR.into(), OFF_CURVE.into()).unwrap();
        assert_eq!(follow.id, OFF_CURVE);
        assert_eq!(follow.path, format!("/pub/pubky.app/follows/{OFF_CURVE}"));
        assert!(v1_create_follow(AUTHOR.into(), OFF_CURVE.into()).is_ok());
        assert_eq!(create_follow(AUTHOR.into(), TARGET.into()).unwrap().id, TARGET);
    }
}
