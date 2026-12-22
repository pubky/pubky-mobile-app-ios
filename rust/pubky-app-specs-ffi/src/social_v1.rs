//! Social v1 (`pubky-social-specs` 1.0.0) URI helpers, write-object builders, versioned post editors and
//! deletion planners exposed to Swift through UniFFI.
//!
//! Mirrors `src/lib.rs` (0.x `legacy_v0`), keeping every write validated by the crate and preserving unknown
//! `$unknown` (`extra`) members on edits (web ADR-0027).

use crate::auth::{runtime, AppError, CancelToken};
use crate::{to_json, SpecsError, SpecsObject, SpecsUserLink};
use base64::Engine as _;
use pubky_social_specs::{
    bookmark_filename, bookmark_target, bookmark_uri_builder, create_bookmark, deletion_paths,
    feed_uri_builder, file_uri_builder, follow_uri_builder, frozen_trim, list_prefix_builder,
    mime_to_ext, mute_uri_builder, plan_delete, post_uri_builder, private_list_prefix_builder,
    sanitize_tag_label, tag_uri_builder,
    traits::{HasIdPath, HasPath, HashId, Root, Validatable, ValidationCtx, PUB_CTX},
    user_uri_builder, Listing, ObjectKind, ParsedUri as SocialParsedUri, PubkyId as SocialPubkyId,
    PubkySocialArticleContent, PubkySocialAttachment, PubkySocialBookmark,
    PubkySocialCollectionContent, PubkySocialCollectionItem, PubkySocialCollectionLayout,
    PubkySocialFeed, PubkySocialFeedConfig, PubkySocialFeedLayout, PubkySocialFeedReach,
    PubkySocialFeedSort, PubkySocialFile, PubkySocialFollow, PubkySocialMute, PubkySocialPost,
    PubkySocialPostKind, PubkySocialTag, PubkySocialUser, PubkySocialUserLink, Resource,
    Visibility, MIME_TO_EXT, PROTOCOL, VALIDATION_LIMITS,
};
use std::collections::HashMap;
use std::io::Read;
use std::str::FromStr;
use std::sync::Arc;

const PRIV_CTX: ValidationCtx = ValidationCtx { root: Root::Priv };

fn social_pubky(id: &str) -> Result<SocialPubkyId, SpecsError> {
    SocialPubkyId::try_from(id).map_err(SpecsError::from)
}

fn social_post_kind(kind: &str) -> Result<PubkySocialPostKind, SpecsError> {
    PubkySocialPostKind::from_str(kind).map_err(SpecsError::from)
}

fn parse_object_kind(kind: &str) -> Result<ObjectKind, SpecsError> {
    match kind {
        "user" => Ok(ObjectKind::User),
        "post" => Ok(ObjectKind::Post),
        "follow" => Ok(ObjectKind::Follow),
        "mute" => Ok(ObjectKind::Mute),
        "bookmark" => Ok(ObjectKind::Bookmark),
        "tag" => Ok(ObjectKind::Tag),
        "file" => Ok(ObjectKind::File),
        "feed" => Ok(ObjectKind::Feed),
        _ => Err(SpecsError::Validation {
            message: format!("Validation Error: Invalid object kind: {kind}"),
        }),
    }
}

fn full_url(author: &str, path: &str) -> String {
    [PROTOCOL, author, path].concat()
}

fn trim_non_empty(value: Option<String>) -> Option<String> {
    value.and_then(|s| {
        let trimmed = frozen_trim(&s);
        (!trimmed.is_empty()).then(|| trimmed.to_string())
    })
}

// MARK: Media URI parsing & MIME lookup (Phase 1 reads, kept unchanged)

/// The `{hash}.{ext}` filename of a v1 public media URI (`pubky://{owner}/pub/social/v1/files/{hash}.{ext}`), extension
/// included, as `pubky-social-specs` parses it (web `mediaFilenameFromUri`). `None` for a 0.x `pubky.app` URI (the v1
/// parser classifies it as a foreign namespace), a private file, any other object and anything the parser refuses.
#[uniffi::export]
pub fn v1_media_filename(uri: String) -> Option<String> {
    match SocialParsedUri::try_from(uri.as_str()) {
        Ok(SocialParsedUri {
            visibility: Visibility::Public,
            resource: Resource::File(filename),
            ..
        }) => Some(filename),
        _ => None,
    }
}

/// The declared type a v1 media filename's extension stands for: the text after the last `.` looked up in the reverse
/// of the specs' `MIME_TO_EXT`, first row wins (`xml` is `application/xml`), and `application/octet-stream` for
/// anything else (`bin` included). Equal to the web's `TYPE_BY_EXTENSION`.
#[uniffi::export]
pub fn media_type_for_filename(filename: String) -> String {
    let ext = filename.rsplit_once('.').map_or(filename.as_str(), |(_, ext)| ext);
    MIME_TO_EXT
        .iter()
        .find(|(_, e)| *e == ext)
        .map_or_else(|| "application/octet-stream".to_string(), |(mime, _)| (*mime).to_string())
}

// MARK: Utilities & URI builders

/// The crate's v1 validation limits as JSON.
#[uniffi::export]
pub fn v1_validation_limits_json() -> String {
    serde_json::to_string(&VALIDATION_LIMITS).expect("VALIDATION_LIMITS always serializes")
}

/// Frozen-trim + ASCII lowercase, the v1 tag label fold.
#[uniffi::export]
pub fn v1_sanitize_tag_label(label: String) -> String {
    sanitize_tag_label(&label)
}

/// Validates and folds a tag label using `PubkySocialTag` rules; returns the canonical label or `SpecsError::Validation`.
#[uniffi::export]
pub fn v1_validate_tag_label(label: String) -> Result<String, SpecsError> {
    let tag = PubkySocialTag::new(
        "pubky://o1gg96ewuojmopcjbz8895478wdtxtzzuxnfjjz8o8e77csa1ngo/pub/social/v1/profile.json"
            .into(),
        label,
    );
    tag.validate(None, &PUB_CTX)?;
    Ok(tag.label)
}

/// `pubky://<user>/pub/social/v1/profile.json`.
#[uniffi::export]
pub fn v1_user_uri(user_id: String) -> String {
    user_uri_builder(user_id)
}

/// Versionless post reference `pubky://<author>/pub/social/v1/posts/<id>`.
#[uniffi::export]
pub fn v1_post_uri(author: String, post_id: String) -> String {
    post_uri_builder(author, post_id)
}

/// `pubky://<author>/pub/social/v1/follows/<followee>.json`.
#[uniffi::export]
pub fn v1_follow_uri(author: String, followee: String) -> String {
    follow_uri_builder(author, followee)
}

/// `pubky://<author>/priv/social/v1/mutes/<mutee>.json`.
#[uniffi::export]
pub fn v1_mute_uri(author: String, mutee: String) -> String {
    mute_uri_builder(author, mutee)
}

/// `pubky://<author>/pub/social/v1/tags/<tag_id>.json`.
#[uniffi::export]
pub fn v1_tag_uri(author: String, tag_id: String) -> String {
    tag_uri_builder(author, tag_id)
}

/// `pubky://<author>/priv/social/v1/bookmarks/<filename>.json`.
#[uniffi::export]
pub fn v1_bookmark_uri(author: String, filename: String) -> String {
    bookmark_uri_builder(author, filename)
}

/// `pubky://<author>/pub/social/v1/files/<hash>.<ext>`.
#[uniffi::export]
pub fn v1_file_uri(author: String, filename: String) -> String {
    file_uri_builder(author, filename)
}

/// `pubky://<author>/priv/social/v1/feeds/<feed_id>.json`.
#[uniffi::export]
pub fn v1_feed_uri(author: String, feed_id: String) -> String {
    feed_uri_builder(author, feed_id)
}

/// `pubky://<user>/pub/social/v1/`.
#[uniffi::export]
pub fn v1_list_prefix(user_id: String) -> String {
    list_prefix_builder(user_id)
}

/// `pubky://<user>/priv/social/v1/`.
#[uniffi::export]
pub fn v1_private_list_prefix(user_id: String) -> String {
    private_list_prefix_builder(user_id)
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct V1ParsedUri {
    pub user_id: String,
    pub visibility: String,
    pub resource: String,
    pub resource_id: Option<String>,
    pub edit_id: Option<String>,
}

/// Parses a `pubky://` URI through `pubky-social-specs`.
#[uniffi::export]
pub fn v1_parse_uri(uri: String) -> Result<V1ParsedUri, SpecsError> {
    let parsed = SocialParsedUri::try_from(uri.as_str()).map_err(SpecsError::from)?;
    let visibility = match parsed.visibility {
        Visibility::Public => "pub",
        Visibility::Private => "priv",
    }
    .to_string();
    let edit_id = match &parsed.resource {
        Resource::Post { version, .. } => version.clone(),
        _ => None,
    };
    Ok(V1ParsedUri {
        user_id: parsed.user_id.to_string(),
        visibility,
        resource: parsed.resource.to_string(),
        resource_id: parsed.resource.id(),
        edit_id,
    })
}

// MARK: Simple objects (follow, mute, tag, bookmark, file, user)

/// `/pub/social/v1/follows/<followee>.json`.
#[uniffi::export]
pub fn v1_create_follow(author: String, followee: String) -> Result<SpecsObject, SpecsError> {
    social_pubky(&author)?;
    let followee_id = social_pubky(&followee)?;
    let follow = PubkySocialFollow::new();
    follow.validate(Some(followee_id.as_ref()), &PUB_CTX)?;
    Ok(SpecsObject {
        id: followee_id.to_string(),
        path: PubkySocialFollow::create_path(followee_id.as_ref()),
        url: follow_uri_builder(author, followee_id.to_string()),
        json: to_json(&follow)?,
    })
}

/// `/priv/social/v1/mutes/<mutee>.json`.
#[uniffi::export]
pub fn v1_create_mute(author: String, mutee: String) -> Result<SpecsObject, SpecsError> {
    social_pubky(&author)?;
    let mutee_id = social_pubky(&mutee)?;
    let mute = PubkySocialMute::new();
    mute.validate(Some(mutee_id.as_ref()), &PRIV_CTX)?;
    Ok(SpecsObject {
        id: mutee_id.to_string(),
        path: PubkySocialMute::create_path(mutee_id.as_ref()),
        url: mute_uri_builder(author, mutee_id.to_string()),
        json: to_json(&mute)?,
    })
}

/// `/pub/social/v1/tags/<hash(uri:label)>.json`.
#[uniffi::export]
pub fn v1_create_tag(author: String, uri: String, label: String) -> Result<SpecsObject, SpecsError> {
    social_pubky(&author)?;
    let tag = PubkySocialTag::new(uri, label);
    let id = tag.create_id();
    tag.validate(Some(&id), &PUB_CTX)?;
    Ok(SpecsObject {
        path: PubkySocialTag::create_path(&id),
        url: tag_uri_builder(author, id.clone()),
        json: to_json(&tag)?,
        id,
    })
}

/// `/priv/social/v1/bookmarks/<filename>.json`.
#[uniffi::export]
pub fn v1_create_bookmark(author: String, target: String) -> Result<SpecsObject, SpecsError> {
    social_pubky(&author)?;
    let created = create_bookmark(&target)?;
    Ok(SpecsObject {
        url: bookmark_uri_builder(author, created.filename.clone()),
        path: created.path,
        json: to_json(&created.bookmark)?,
        id: created.filename,
    })
}

/// The v1 bookmark filename (without `.json`) for `target`, used to check/delete a bookmark.
#[uniffi::export]
pub fn v1_bookmark_filename(target: String) -> Result<String, SpecsError> {
    bookmark_filename(&target).map_err(SpecsError::from)
}

/// Decodes the canonical target URI from a stored v1 bookmark's filename (without `.json`) and JSON body.
#[uniffi::export]
pub fn v1_bookmark_target(filename: String, json: String) -> Result<String, SpecsError> {
    let content: PubkySocialBookmark = serde_json::from_str(&json).map_err(|e| {
        SpecsError::Validation { message: format!("Validation Error: Invalid bookmark JSON: {e}") }
    })?;
    bookmark_target(&filename, &content).map_err(SpecsError::from)
}

/// A v1 content-addressed media upload: raw bytes PUT at `path`, no separate JSON file record.
#[derive(Debug, Clone, uniffi::Record)]
pub struct V1MediaFile {
    pub id: String,
    pub filename: String,
    pub path: String,
    pub url: String,
    pub size: u64,
    pub content_hash: String,
}

/// The id of the media whose BLAKE3 hash is `hash`: its first 16 bytes in Crockford base32. A copy of the specs' private
/// `hash_id_from`, whose only public way in, `PubkySocialFile::create_id`, needs the whole file in memory.
fn media_id(hash: &blake3::Hash) -> String {
    const CROCKFORD: &[u8; 32] = b"0123456789ABCDEFGHJKMNPQRSTVWXYZ";
    let half: [u8; 16] = std::array::from_fn(|i| hash.as_bytes()[i]);
    let bits = u128::from_be_bytes(half);
    // 25 characters of 5 bits, then the last 3 bits padded with zeros.
    (0..26)
        .map(|i| if i < 25 { bits >> (123 - 5 * i) } else { bits << 2 })
        .map(|digit| char::from(CROCKFORD[(digit & 31) as usize]))
        .collect()
}

/// `PubkySocialFile::validate`'s size rule for a file that is not in memory. The limit is the specs' own; only the
/// oversize text is a copy, since the specs give it for bytes alone.
fn validate_media_size(size: u64) -> Result<(), SpecsError> {
    if size > VALIDATION_LIMITS.max_file_size_bytes as u64 {
        return Err("Validation Error: File size exceeds maximum limit of 100MB".to_string().into());
    }
    if size == 0 {
        PubkySocialFile(Vec::new()).validate(None)?;
    }
    Ok(())
}

/// The one derivation of a descriptor, for `v1_create_file` and `v1_create_file_from_path`. `author` is checked already.
fn media_file(
    author: String,
    size: u64,
    hash: &blake3::Hash,
    content_type: &str,
) -> Result<V1MediaFile, SpecsError> {
    validate_media_size(size)?;
    let id = media_id(hash);
    let filename = format!("{id}.{}", mime_to_ext(content_type));
    Ok(V1MediaFile {
        path: PubkySocialFile::create_path(&filename),
        url: file_uri_builder(author, filename.clone()),
        id,
        filename,
        size,
        content_hash: base64::engine::general_purpose::STANDARD.encode(hash.as_bytes()),
    })
}

/// `/pub/social/v1/files/<hash>.<ext>`: hashes `data` and picks the canonical extension from `content_type`.
#[uniffi::export]
pub fn v1_create_file(
    author: String,
    data: Vec<u8>,
    content_type: String,
) -> Result<V1MediaFile, SpecsError> {
    social_pubky(&author)?;
    media_file(author, data.len() as u64, &blake3::hash(&data), &content_type)
}

/// How much of a file is in memory at a time while it is hashed, and the most that is read after a cancellation.
const HASH_CHUNK: usize = 64 * 1024;

/// `v1_create_file` for the file at `path`, without holding it in memory: it is read in chunks on a thread of the crate's
/// own. For the same bytes the descriptor is the same.
///
/// - `AppError::Validation`, with `v1_create_file`'s message, for what that refuses: a bad author, an empty file, one over
///   the limit (refused from its size, before it is read).
/// - `AppError::NotFound` when `path` gives no whole file: nothing there, not a regular file, not readable, or a length
///   that changed. A change of length is noticed up to the last read that gives data, and growth also at the end; a
///   change that keeps the length is not noticed. So stage the file first.
/// - `AppError::Cancelled` once `cancel` is cancelled. The file is no longer being read when this returns.
///
/// A caller that abandons the call has to cancel `cancel`: dropping the future alone leaves the file being read to its
/// end.
#[uniffi::export(async_runtime = "tokio")]
pub async fn v1_create_file_from_path(
    author: String,
    path: String,
    content_type: String,
    cancel: Arc<CancelToken>,
) -> Result<V1MediaFile, AppError> {
    // Not through `auth::work`, which answers a cancellation at once and would leave this thread to finish its chunk.
    runtime()
        .spawn_blocking(move || describe_file(author, &path, &content_type, &cancel))
        .await
        .map_err(|_| AppError::Network)?
}

fn describe_file(
    author: String,
    path: &str,
    content_type: &str,
    cancel: &CancelToken,
) -> Result<V1MediaFile, AppError> {
    let refused = |SpecsError::Validation { message }| AppError::Validation { message };
    if cancel.is_cancelled() {
        return Err(AppError::Cancelled);
    }
    social_pubky(&author).map_err(refused)?;
    // Looked at before it is opened: opening a named pipe would wait for a writer.
    if !std::fs::metadata(path).is_ok_and(|found| found.is_file()) {
        return Err(AppError::NotFound);
    }
    let file = std::fs::File::open(path).map_err(|_| AppError::NotFound)?;
    let size = file.metadata().map_err(|_| AppError::NotFound)?.len();
    validate_media_size(size).map_err(refused)?;
    let hash = hash_exactly(file, size, cancel)?;
    media_file(author, size, &hash, content_type).map_err(refused)
}

/// The BLAKE3 hash of `file`, which has to hold exactly `size` bytes: a byte less or more is `NotFound`, the first byte
/// more ending it. `cancel` is looked at before every read.
fn hash_exactly(mut file: impl Read, size: u64, cancel: &CancelToken) -> Result<blake3::Hash, AppError> {
    let mut hasher = blake3::Hasher::new();
    let mut chunk = vec![0; HASH_CHUNK];
    let mut total = 0;
    loop {
        if cancel.is_cancelled() {
            return Err(AppError::Cancelled);
        }
        let count = match file.read(&mut chunk) {
            Ok(count) => count,
            Err(error) if error.kind() == std::io::ErrorKind::Interrupted => continue,
            Err(_) => return Err(AppError::NotFound),
        };
        total += count as u64;
        if total > size || (count == 0 && total < size) {
            return Err(AppError::NotFound);
        }
        if count == 0 {
            return Ok(hasher.finalize());
        }
        hasher.update(&chunk[..count]);
    }
}

/// `/pub/social/v1/profile.json`. When `existing_json` is supplied, unknown members (`extra`) on the stored profile
/// survive the rewrite (ADR-0027).
#[uniffi::export]
pub fn v1_create_user(
    author: String,
    name: String,
    bio: Option<String>,
    image: Option<String>,
    links: Option<Vec<SpecsUserLink>>,
    status: Option<String>,
    existing_json: Option<String>,
) -> Result<SpecsObject, SpecsError> {
    social_pubky(&author)?;
    let links = links.map(|links| {
        links
            .into_iter()
            .map(|link| PubkySocialUserLink::new(link.title, link.url))
            .collect()
    });
    let mut user = PubkySocialUser::new(name, bio, image, links, status);
    if let Some(raw) = existing_json {
        let previous: PubkySocialUser = serde_json::from_str(&raw).map_err(|e| {
            SpecsError::Validation {
                message: format!("Validation Error: Invalid existing profile JSON: {e}"),
            }
        })?;
        user.extra = previous.extra;
    }
    user.validate(None, &PUB_CTX)?;
    Ok(SpecsObject {
        id: String::new(),
        path: PubkySocialUser::create_path(),
        url: user_uri_builder(author),
        json: to_json(&user)?,
    })
}

// MARK: Posts, articles and collections (versioned writes & edits)

#[derive(Debug, Clone, uniffi::Record)]
pub struct V1Attachment {
    pub uri: String,
    pub alt: Option<String>,
    pub name: Option<String>,
}

/// A write-ready v1 post version: `json` is PUT at `version_url` (`path`), while `url` is the versionless reference.
#[derive(Debug, Clone, uniffi::Record)]
pub struct V1PostObject {
    pub id: String,
    pub edit_id: String,
    pub path: String,
    pub url: String,
    pub version_url: String,
    pub json: String,
}

fn to_social_attachments(attachments: Vec<V1Attachment>) -> Vec<PubkySocialAttachment> {
    attachments
        .into_iter()
        .map(|a| PubkySocialAttachment::new(a.uri, a.alt, a.name))
        .collect()
}

fn post_object(
    author: &str,
    version: pubky_social_specs::MintedVersion,
    post: &PubkySocialPost,
) -> Result<V1PostObject, SpecsError> {
    Ok(V1PostObject {
        url: post_uri_builder(author.to_string(), version.id.clone()),
        version_url: full_url(author, &version.path),
        id: version.id,
        edit_id: version.edit_id,
        path: version.path,
        json: to_json(post)?,
    })
}

/// `/pub/social/v1/posts/<id>/<id>.json`; `kind` is one of note|article|image|video|link|file|collection.
#[uniffi::export]
pub fn v1_create_post(
    author: String,
    content: String,
    kind: String,
    parent: Option<String>,
    embed: Option<String>,
    attachments: Vec<V1Attachment>,
    lock: Option<String>,
) -> Result<V1PostObject, SpecsError> {
    let owner = social_pubky(&author)?;
    let kind = social_post_kind(&kind)?;
    let post = PubkySocialPost::new_with_lock(
        content,
        kind,
        parent,
        embed,
        to_social_attachments(attachments),
        lock,
    );
    let version = post.create_version(Root::Pub, &owner, None)?;
    post_object(&author, version, &post)
}

/// Mints the next version (`/pub/social/v1/posts/<id>/<edit_id>.json`) of an existing v1 post, replacing only
/// `content` and preserving `kind`, `parent`, `embed`, `attachments`, `lock` and unknown members (`extra`).
#[uniffi::export]
pub fn v1_edit_post(
    author: String,
    post_id: String,
    head_edit_id: String,
    existing_json: String,
    content: String,
) -> Result<V1PostObject, SpecsError> {
    let owner = social_pubky(&author)?;
    let mut post: PubkySocialPost = serde_json::from_str(&existing_json).map_err(|e| {
        SpecsError::Validation { message: format!("Validation Error: Invalid post JSON: {e}") }
    })?;
    post.content = frozen_trim(&content).to_string();
    let version = post.edit_version(&post_id, &head_edit_id, Root::Pub, &owner, None)?;
    post_object(&author, version, &post)
}

/// `/pub/social/v1/posts/<id>/<id>.json` with `kind = "article"` and `{title, body, cover_image?}` envelope.
#[uniffi::export]
pub fn v1_create_article(
    author: String,
    title: String,
    body: String,
    cover_image: Option<String>,
    attachments: Vec<V1Attachment>,
    lock: Option<String>,
) -> Result<V1PostObject, SpecsError> {
    let owner = social_pubky(&author)?;
    let post = PubkySocialPost::new_article(
        title,
        body,
        cover_image,
        None,
        None,
        to_social_attachments(attachments),
        lock,
    );
    let version = post.create_version(Root::Pub, &owner, None)?;
    post_object(&author, version, &post)
}

/// Edits a v1 article's title, body and cover image, preserving post-level and envelope-level unknown members.
#[uniffi::export]
pub fn v1_edit_article(
    author: String,
    post_id: String,
    head_edit_id: String,
    existing_json: String,
    title: String,
    body: String,
    cover_image: Option<String>,
) -> Result<V1PostObject, SpecsError> {
    let owner = social_pubky(&author)?;
    let mut post: PubkySocialPost = serde_json::from_str(&existing_json).map_err(|e| {
        SpecsError::Validation { message: format!("Validation Error: Invalid post JSON: {e}") }
    })?;
    if post.kind != PubkySocialPostKind::Article {
        return Err(SpecsError::Validation {
            message: format!("Validation Error: Expected article post, found {}", post.kind),
        });
    }
    let mut envelope: PubkySocialArticleContent =
        serde_json::from_str(&post.content).map_err(|e| SpecsError::Validation {
            message: format!("Validation Error: Invalid article envelope JSON: {e}"),
        })?;
    envelope.title = frozen_trim(&title).to_string();
    envelope.body = body;
    envelope.cover_image = cover_image;
    post.content = to_json(&envelope)?;
    let version = post.edit_version(&post_id, &head_edit_id, Root::Pub, &owner, None)?;
    post_object(&author, version, &post)
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct V1CollectionItem {
    pub uri: String,
    pub note: Option<String>,
}

fn parse_collection_layout(
    layout: Option<String>,
) -> Result<Option<PubkySocialCollectionLayout>, SpecsError> {
    layout
        .map(|s| PubkySocialCollectionLayout::from_str(&s).map_err(SpecsError::from))
        .transpose()
}

/// `/pub/social/v1/posts/<id>/<id>.json` with `kind = "collection"` and `{name, description?, items, cover_image?, layout?}`.
#[uniffi::export]
pub fn v1_create_collection(
    author: String,
    name: String,
    description: Option<String>,
    items: Vec<V1CollectionItem>,
    cover_image: Option<String>,
    layout: Option<String>,
) -> Result<V1PostObject, SpecsError> {
    let owner = social_pubky(&author)?;
    let layout = parse_collection_layout(layout)?;
    let items = items
        .into_iter()
        .map(|i| PubkySocialCollectionItem::new(i.uri, i.note))
        .collect();
    let post = PubkySocialPost::new_collection(name, description, items, cover_image, layout);
    let version = post.create_version(Root::Pub, &owner, None)?;
    post_object(&author, version, &post)
}

/// Edits a v1 collection post, preserving post-level, envelope-level and per-item unknown members (`extra`).
#[uniffi::export]
pub fn v1_edit_collection(
    author: String,
    post_id: String,
    head_edit_id: String,
    existing_json: String,
    name: String,
    description: Option<String>,
    items: Vec<V1CollectionItem>,
    cover_image: Option<String>,
    layout: Option<String>,
) -> Result<V1PostObject, SpecsError> {
    let owner = social_pubky(&author)?;
    let layout = parse_collection_layout(layout)?;
    let mut post: PubkySocialPost = serde_json::from_str(&existing_json).map_err(|e| {
        SpecsError::Validation { message: format!("Validation Error: Invalid post JSON: {e}") }
    })?;
    if post.kind != PubkySocialPostKind::Collection {
        return Err(SpecsError::Validation {
            message: format!("Validation Error: Expected collection post, found {}", post.kind),
        });
    }
    let mut envelope: PubkySocialCollectionContent =
        serde_json::from_str(&post.content).map_err(|e| SpecsError::Validation {
            message: format!("Validation Error: Invalid collection envelope JSON: {e}"),
        })?;
    let mut existing_extras: HashMap<String, serde_json::Map<String, serde_json::Value>> = envelope
        .items
        .into_iter()
        .filter(|i| !i.extra.is_empty())
        .map(|i| (i.uri, i.extra))
        .collect();
    envelope.name = frozen_trim(&name).to_string();
    envelope.description = trim_non_empty(description);
    envelope.items = items
        .into_iter()
        .map(|i| {
            let mut item = PubkySocialCollectionItem::new(i.uri, i.note);
            if let Some(extra) = existing_extras.remove(&item.uri) {
                item.extra = extra;
            }
            item
        })
        .collect();
    envelope.cover_image = cover_image;
    envelope.layout = layout;
    post.content = to_json(&envelope)?;
    let version = post.edit_version(&post_id, &head_edit_id, Root::Pub, &owner, None)?;
    post_object(&author, version, &post)
}

// MARK: Feeds

#[derive(Debug, Clone, uniffi::Record)]
pub struct V1FeedConfig {
    pub tags: Option<Vec<String>>,
    pub domain_tags: Option<Vec<String>>,
    pub reach: String,
    pub layout: String,
    pub sort: String,
    pub content: Option<String>,
}

/// `/priv/social/v1/feeds/<hash>.json`.
#[uniffi::export]
pub fn v1_create_feed(
    author: String,
    name: String,
    icon: String,
    config: V1FeedConfig,
) -> Result<SpecsObject, SpecsError> {
    social_pubky(&author)?;
    let reach = PubkySocialFeedReach::from_str(&config.reach)?;
    let layout = PubkySocialFeedLayout::from_str(&config.layout)?;
    let sort = PubkySocialFeedSort::from_str(&config.sort)?;
    let content = config
        .content
        .map(|c| social_post_kind(&c))
        .transpose()?;
    let feed_config = PubkySocialFeedConfig::new(
        config.tags,
        config.domain_tags,
        reach,
        layout,
        sort,
        content,
    )?;
    let feed = PubkySocialFeed::new(feed_config, name, icon);
    let id = feed.derive_id()?;
    Ok(SpecsObject {
        path: PubkySocialFeed::create_path_in(Root::Priv, &id),
        url: feed_uri_builder(author, id.clone()),
        json: to_json(&feed)?,
        id,
    })
}

// MARK: Deletion planning

#[derive(Debug, Clone, uniffi::Enum)]
pub enum V1DeletionListing {
    Path {
        path: String,
    },
    V0File {
        path: String,
        src: String,
    },
    V0Tag {
        path: String,
        uri: String,
        label: String,
        src: Option<String>,
        content_type: Option<String>,
    },
}

/// Ordered homeserver paths to DELETE for one logical object across legacy and v1 roots (`pubky_social_specs::deletion_paths`).
#[uniffi::export]
pub fn v1_deletion_paths(
    kind: String,
    id: String,
    listings: Vec<V1DeletionListing>,
) -> Result<Vec<String>, SpecsError> {
    let kind = parse_object_kind(&kind)?;
    let converted: Vec<Listing> = listings
        .into_iter()
        .map(|entry| match entry {
            V1DeletionListing::Path { path } => Ok(Listing::Path(path)),
            V1DeletionListing::V0File { path, src } => {
                serde_json::from_value(serde_json::json!({ "path": path, "src": src }))
                    .map_err(|e| SpecsError::from(e.to_string()))
            }
            V1DeletionListing::V0Tag { path, uri, label, src, content_type } => {
                serde_json::from_value(serde_json::json!({
                    "path": path,
                    "uri": uri,
                    "label": label,
                    "src": src,
                    "contentType": content_type,
                }))
                .map_err(|e| SpecsError::from(e.to_string()))
            }
        })
        .collect::<Result<_, _>>()?;
    deletion_paths(kind, &id, &converted).map_err(SpecsError::from)
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct V1PostDeletePlan {
    pub deletes: Vec<String>,
    pub media_gc_candidates: Vec<String>,
}

/// Ordered paths to DELETE for a post across legacy and v1 roots plus owned media GC candidates (`plan_delete`).
#[uniffi::export]
pub fn v1_plan_post_delete(
    owner: String,
    post_id: String,
    legacy_paths: Vec<String>,
    v1_public_paths: Vec<String>,
    v1_private_paths: Vec<String>,
    version_jsons: Vec<String>,
) -> Result<V1PostDeletePlan, SpecsError> {
    let owner_id = social_pubky(&owner)?;
    let mut v1_copies: Vec<(Root, String)> =
        Vec::with_capacity(v1_public_paths.len() + v1_private_paths.len());
    for path in v1_public_paths {
        v1_copies.push((Root::Pub, path));
    }
    for path in v1_private_paths {
        v1_copies.push((Root::Priv, path));
    }
    let parsed_versions: Vec<PubkySocialPost> = version_jsons
        .iter()
        .map(|raw| {
            serde_json::from_str(raw).map_err(|e| SpecsError::Validation {
                message: format!("Validation Error: Invalid post JSON: {e}"),
            })
        })
        .collect::<Result<_, _>>()?;
    let plan = plan_delete(&post_id, &legacy_paths, &v1_copies, &parsed_versions, &owner_id)?;
    Ok(V1PostDeletePlan {
        deletes: plan.deletes,
        media_gc_candidates: plan.media_gc_candidates,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use pubky_social_specs::STRIP_SET;

    const OWNER: &str = "h3trkwbj8p4df99xid7tq955eu6s54zhgh5yrigmttz3soz5g7cy";
    const OTHER: &str = "ihgjy51fdnaingcp8rum1omfzd6p8bhm7usune41grd97dho5cwy";
    const HASH: &str = "AKSZ57W2RFKHV1EHK007FQQ8TW";

    fn v1_public(filename: &str) -> String {
        format!("pubky://{OWNER}/pub/social/v1/files/{filename}")
    }

    #[test]
    fn v1_public_media_gives_the_raw_filename() {
        for ext in ["jpg", "png", "mp4"] {
            let filename = format!("{HASH}.{ext}");
            assert_eq!(v1_media_filename(v1_public(&filename)), Some(filename.clone()), "{ext}");
        }
    }

    #[test]
    fn anything_but_v1_public_media_gives_none() {
        let refused = [
            format!("pubky://{OWNER}/pub/pubky.app/files/0034A0X7NJ52G"),
            format!("pubky://{OWNER}/priv/social/v1/files/{HASH}.png"),
            HASH.to_string(),
            format!("pubky://{OWNER}"),
            format!("pubky://{OWNER}/pub/pubky.app/posts/0034A0X7NJ52G"),
            format!("pubky://{OWNER}/pub/social/v1/posts/0034A0X7NJ52G"),
            format!("pubky://{OWNER}/pub/social/v1/files/{HASH}"),
            format!("pubky://{OWNER}/pub/social/v1/files/{HASH}.JPG"),
            format!("pubky://{OWNER}/pub/social/v2/files/{HASH}.png"),
            "https://example.com/a.png".to_string(),
            String::new(),
        ];
        for uri in refused {
            assert_eq!(v1_media_filename(uri.clone()), None, "{uri}");
        }
    }

    #[test]
    fn every_strip_set_extension_has_one_type() {
        let expected = [
            ("bin", "application/octet-stream"),
            ("css", "text/css"),
            ("csv", "text/csv"),
            ("gif", "image/gif"),
            ("html", "text/html"),
            ("jpg", "image/jpeg"),
            ("js", "application/javascript"),
            ("json", "application/json"),
            ("mp3", "audio/mpeg"),
            ("mp4", "video/mp4"),
            ("mpeg", "video/mpeg"),
            ("pdf", "application/pdf"),
            ("png", "image/png"),
            ("svg", "image/svg+xml"),
            ("txt", "text/plain"),
            ("wav", "audio/wav"),
            ("webp", "image/webp"),
            ("xml", "application/xml"),
            ("zip", "application/zip"),
        ];
        assert_eq!(expected.len(), STRIP_SET.len());
        for (ext, mime) in expected {
            assert!(STRIP_SET.contains(&ext), "{ext}");
            assert_eq!(media_type_for_filename(format!("{HASH}.{ext}")), mime, "{ext}");
        }
    }

    #[test]
    fn an_unknown_or_missing_extension_is_octet_stream() {
        assert_eq!(media_type_for_filename(format!("{HASH}.heic")), "application/octet-stream");
        assert_eq!(media_type_for_filename(format!("{HASH}.JPG")), "application/octet-stream");
        assert_eq!(media_type_for_filename(HASH.to_string()), "application/octet-stream");
        assert_eq!(media_type_for_filename("a.b.png".to_string()), "image/png", "the text after the last dot");
    }

    #[test]
    fn v1_builders_produce_canonical_paths_and_preserve_unknown_members() {
        let follow = v1_create_follow(OWNER.into(), OTHER.into()).unwrap();
        assert_eq!(follow.path, format!("/pub/social/v1/follows/{OTHER}.json"));

        let mute = v1_create_mute(OWNER.into(), OTHER.into()).unwrap();
        assert_eq!(mute.path, format!("/priv/social/v1/mutes/{OTHER}.json"));

        let post = v1_create_post(
            OWNER.into(),
            "  hello v1  ".into(),
            "note".into(),
            None,
            None,
            vec![],
            None,
        )
        .unwrap();
        assert_eq!(post.id, post.edit_id);
        assert_eq!(post.path, format!("/pub/social/v1/posts/{}/{}.json", post.id, post.id));
        assert_eq!(post.url, format!("pubky://{OWNER}/pub/social/v1/posts/{}", post.id));

        // Inject an unknown field and verify edit preserves it and advances edit_id.
        let mut raw: serde_json::Value = serde_json::from_str(&post.json).unwrap();
        raw["future_field"] = serde_json::json!("keep-me");
        let edited = v1_edit_post(
            OWNER.into(),
            post.id.clone(),
            post.edit_id.clone(),
            raw.to_string(),
            "updated".into(),
        )
        .unwrap();
        assert_eq!(edited.id, post.id);
        assert!(edited.edit_id > post.edit_id);
        let edited_val: serde_json::Value = serde_json::from_str(&edited.json).unwrap();
        assert_eq!(edited_val["content"], "updated");
        assert_eq!(edited_val["future_field"], "keep-me");

        // Tag on the v1 post.
        let tag = v1_create_tag(OWNER.into(), post.url.clone(), " Pubky ".into()).unwrap();
        assert_eq!(tag.path, format!("/pub/social/v1/tags/{}.json", tag.id));
        assert!(tag.json.contains("\"label\":\"pubky\""));

        // Bookmark round-trip.
        let bookmark = v1_create_bookmark(OWNER.into(), post.url.clone()).unwrap();
        assert!(bookmark.path.starts_with("/priv/social/v1/bookmarks/"));
        assert_eq!(v1_bookmark_filename(post.url.clone()).unwrap(), bookmark.id);
        assert_eq!(v1_bookmark_target(bookmark.id, bookmark.json).unwrap(), post.url);

        // File matches specs KAT ([1, 2] -> PZBQ010FF079VVZPQG1RNFN6DR).
        let file = v1_create_file(OWNER.into(), vec![1, 2], "image/png".into()).unwrap();
        assert_eq!(file.id, "PZBQ010FF079VVZPQG1RNFN6DR");
        assert_eq!(file.filename, "PZBQ010FF079VVZPQG1RNFN6DR.png");
        assert_eq!(file.path, "/pub/social/v1/files/PZBQ010FF079VVZPQG1RNFN6DR.png");

        // User edit preserves unknown members.
        let existing_profile = serde_json::json!({
            "name": "Old",
            "bio": null,
            "image": null,
            "links": null,
            "status": null,
            "custom_ext": 42
        })
        .to_string();
        let user = v1_create_user(
            OWNER.into(),
            "Alice".into(),
            Some("Bio".into()),
            Some(file.url.clone()),
            Some(vec![SpecsUserLink { title: "Web".into(), url: "https://pubky.app/".into() }]),
            Some("away".into()),
            Some(existing_profile),
        )
        .unwrap();
        assert_eq!(user.path, "/pub/social/v1/profile.json");
        let user_val: serde_json::Value = serde_json::from_str(&user.json).unwrap();
        assert_eq!(user_val["custom_ext"], 42);
        assert_eq!(user_val["name"], "Alice");

        // Article create & edit preserve unknown members in both post and envelope.
        let article = v1_create_article(
            OWNER.into(),
            "  Title  ".into(),
            "Body".into(),
            Some(file.url.clone()),
            vec![],
            None,
        )
        .unwrap();
        let mut art_post: serde_json::Value = serde_json::from_str(&article.json).unwrap();
        let mut art_env: serde_json::Value =
            serde_json::from_str(art_post["content"].as_str().unwrap()).unwrap();
        art_env["subtitle"] = serde_json::json!("Sub");
        art_post["content"] = serde_json::Value::String(art_env.to_string());
        art_post["post_ext"] = serde_json::json!(true);
        let art_edited = v1_edit_article(
            OWNER.into(),
            article.id.clone(),
            article.edit_id.clone(),
            art_post.to_string(),
            "New Title".into(),
            "New Body".into(),
            Some(file.url.clone()),
        )
        .unwrap();
        let art_edited_val: serde_json::Value = serde_json::from_str(&art_edited.json).unwrap();
        assert_eq!(art_edited_val["post_ext"], true);
        let art_edited_env: serde_json::Value =
            serde_json::from_str(art_edited_val["content"].as_str().unwrap()).unwrap();
        assert_eq!(art_edited_env["title"], "New Title");
        assert_eq!(art_edited_env["subtitle"], "Sub");

        // Collection create & edit preserve envelope and per-item extra.
        let coll = v1_create_collection(
            OWNER.into(),
            "List".into(),
            Some("Desc".into()),
            vec![V1CollectionItem { uri: post.url.clone(), note: Some("good".into()) }],
            Some(file.url.clone()),
            Some("grid".into()),
        )
        .unwrap();
        let mut coll_post: serde_json::Value = serde_json::from_str(&coll.json).unwrap();
        let mut coll_env: serde_json::Value =
            serde_json::from_str(coll_post["content"].as_str().unwrap()).unwrap();
        coll_env["items"][0]["extra_flag"] = serde_json::json!(7);
        coll_post["content"] = serde_json::Value::String(coll_env.to_string());
        let coll_edited = v1_edit_collection(
            OWNER.into(),
            coll.id.clone(),
            coll.edit_id.clone(),
            coll_post.to_string(),
            "List 2".into(),
            None,
            vec![V1CollectionItem { uri: post.url.clone(), note: Some("better".into()) }],
            Some(file.url.clone()),
            Some("list".into()),
        )
        .unwrap();
        let coll_edited_val: serde_json::Value = serde_json::from_str(&coll_edited.json).unwrap();
        let coll_edited_env: serde_json::Value =
            serde_json::from_str(coll_edited_val["content"].as_str().unwrap()).unwrap();
        assert_eq!(coll_edited_env["name"], "List 2");
        assert_eq!(coll_edited_env["items"][0]["extra_flag"], 7);

        // Feed config id stays stable across renames.
        let cfg = V1FeedConfig {
            tags: Some(vec!["Pubky".into(), "bitcoin".into()]),
            domain_tags: None,
            reach: "all".into(),
            layout: "cards".into(),
            sort: "recent".into(),
            content: Some("note".into()),
        };
        let feed1 = v1_create_feed(OWNER.into(), "One".into(), "activity".into(), cfg.clone()).unwrap();
        let feed2 = v1_create_feed(OWNER.into(), "Two".into(), "pickaxe".into(), cfg).unwrap();
        assert_eq!(feed1.id, feed2.id);
        assert_eq!(feed1.path, format!("/priv/social/v1/feeds/{}.json", feed1.id));

        // Deletion planning orders legacy before v1 and reports media GC candidates.
        let follow_del = v1_deletion_paths("follow".into(), OTHER.into(), vec![]).unwrap();
        assert_eq!(
            follow_del,
            vec![
                format!("/pub/pubky.app/follows/{OTHER}"),
                format!("/pub/social/v1/follows/{OTHER}.json"),
            ]
        );
        let plan = v1_plan_post_delete(
            OWNER.into(),
            article.id.clone(),
            vec![format!("/pub/pubky.app/posts/{}", article.id)],
            vec![article.path.clone()],
            vec![],
            vec![article.json.clone()],
        )
        .unwrap();
        assert_eq!(
            plan.deletes,
            vec![format!("/pub/pubky.app/posts/{}", article.id), article.path]
        );
        assert_eq!(plan.media_gc_candidates, vec![file.path]);
    }

    /// A file in the temp folder, removed when the test ends.
    struct TempFile(std::path::PathBuf);

    impl TempFile {
        fn new(name: &str, bytes: &[u8]) -> Self {
            let path = std::env::temp_dir().join(format!("v1-media-{name}-{}", std::process::id()));
            std::fs::write(&path, bytes).unwrap();
            Self(path)
        }

        /// `size` zero bytes that take no room on disk.
        fn sparse(name: &str, size: u64) -> Self {
            let file = Self::new(name, &[]);
            file.set_len(size);
            file
        }

        fn set_len(&self, size: u64) {
            std::fs::OpenOptions::new().write(true).open(&self.0).unwrap().set_len(size).unwrap();
        }

        fn path(&self) -> String {
            self.0.to_str().unwrap().into()
        }
    }

    impl Drop for TempFile {
        fn drop(&mut self) {
            let _ = std::fs::remove_file(&self.0);
        }
    }

    fn from_path(author: &str, path: String, content_type: &str) -> Result<V1MediaFile, AppError> {
        futures_executor::block_on(v1_create_file_from_path(
            author.into(),
            path,
            content_type.into(),
            CancelToken::new(),
        ))
    }

    fn fields(file: V1MediaFile) -> [String; 6] {
        [file.id, file.filename, file.path, file.url, file.size.to_string(), file.content_hash]
    }

    /// Both functions against the specs' own `create_file`, which neither calls.
    fn assert_same_descriptor(bytes: Vec<u8>, content_type: &str) {
        let label = format!("{} bytes, {content_type:?}", bytes.len());
        let file = TempFile::new("same", &bytes);
        let specs = PubkySocialFile::create_file(bytes.clone(), content_type, Root::Pub).unwrap();
        let expected = [
            specs.id,
            specs.path.rsplit_once('/').unwrap().1.to_string(),
            specs.path.clone(),
            format!("pubky://{OWNER}{}", specs.path),
            bytes.len().to_string(),
            base64::engine::general_purpose::STANDARD.encode(blake3::hash(&bytes).as_bytes()),
        ];
        let from_bytes = v1_create_file(OWNER.into(), bytes, content_type.into()).unwrap();
        assert_eq!(fields(from_bytes), expected, "{label}");
        let from_file = from_path(OWNER, file.path(), content_type).unwrap();
        assert_eq!(fields(from_file), expected, "{label}");
    }

    #[test]
    fn a_path_and_its_bytes_give_the_specs_descriptor() {
        let file = TempFile::new("vector", &[1, 2]);
        assert_eq!(
            fields(from_path(OWNER, file.path(), "image/png").unwrap()),
            [
                "PZBQ010FF079VVZPQG1RNFN6DR".to_string(),
                "PZBQ010FF079VVZPQG1RNFN6DR.png".to_string(),
                "/pub/social/v1/files/PZBQ010FF079VVZPQG1RNFN6DR.png".to_string(),
                v1_public("PZBQ010FF079VVZPQG1RNFN6DR.png"),
                "2".to_string(),
                "t9dwBA94Dp3v9rwDir6mbhCLiNCY0W0kzXSG62cQYLI=".to_string(),
            ]
        );
        for size in [
            1,
            1024,
            1025,
            HASH_CHUNK - 1,
            HASH_CHUNK,
            HASH_CHUNK + 1,
            2 * HASH_CHUNK,
            3 * HASH_CHUNK + 7,
        ] {
            assert_same_descriptor((0..size).map(|i| (i % 251) as u8).collect(), "video/mp4");
        }
        let unmapped = ["image/heic", "", " image/png", "IMAGE/PNG; charset=binary"];
        for content_type in MIME_TO_EXT.iter().map(|(mime, _)| *mime).chain(unmapped) {
            assert_same_descriptor(vec![1, 2], content_type);
        }
    }

    #[test]
    fn a_path_is_refused_as_its_bytes_are() {
        let limit = VALIDATION_LIMITS.max_file_size_bytes;
        let small = TempFile::new("refused-small", &[1, 2]);
        let empty = TempFile::new("refused-empty", &[]);
        let oversize = TempFile::sparse("refused-oversize", limit as u64 + 1);
        for (author, file, size) in [
            ("not-a-pubky", &small, 2),
            (OWNER, &empty, 0),
            (OWNER, &oversize, limit + 1),
        ] {
            let SpecsError::Validation { message } =
                v1_create_file(author.into(), vec![0; size], "image/png".into()).unwrap_err();
            if author == OWNER {
                let specs = PubkySocialFile::create_file(vec![0; size], "image/png", Root::Pub);
                assert_eq!(message, specs.unwrap_err());
            }
            assert_eq!(
                from_path(author, file.path(), "image/png").unwrap_err(),
                AppError::Validation { message }
            );
        }
        // The largest file allowed, the other side of the limit.
        let largest = TempFile::sparse("largest", limit as u64);
        assert_eq!(from_path(OWNER, largest.path(), "video/mp4").unwrap().size, limit as u64);
    }

    #[test]
    fn a_path_without_a_readable_file_is_not_found() {
        let missing = TempFile::new("missing", &[1]);
        std::fs::remove_file(&missing.0).unwrap();
        let directory = std::env::temp_dir().to_str().unwrap().to_string();
        for path in [missing.path(), directory, String::new()] {
            assert_eq!(from_path(OWNER, path, "image/png").unwrap_err(), AppError::NotFound);
        }
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let locked = TempFile::new("locked", &[1]);
            std::fs::set_permissions(&locked.0, std::fs::Permissions::from_mode(0)).unwrap();
            // Root reads it anyway.
            if std::fs::File::open(&locked.0).is_err() {
                let refused = from_path(OWNER, locked.path(), "image/png").unwrap_err();
                assert_eq!(refused, AppError::NotFound);
            }
        }
    }

    /// The file, calling `after` with the number of each read once it is done.
    struct Watched<F>(std::fs::File, usize, F);

    impl<F: FnMut(usize)> Read for Watched<F> {
        fn read(&mut self, buffer: &mut [u8]) -> std::io::Result<usize> {
            let count = self.0.read(buffer)?;
            self.1 += 1;
            (self.2)(self.1);
            Ok(count)
        }
    }

    #[test]
    fn a_file_whose_length_changes_while_it_is_read_gives_no_hash() {
        let size = 4 * HASH_CHUNK as u64;
        // The new length, set after the first read, and the reads until it is noticed.
        for (new_size, expected_reads) in [
            (HASH_CHUNK as u64, 2),
            (size - 1, 5),
            (size + 1, 5),
            (100 * size, 5),
        ] {
            let file = TempFile::sparse("changed", size);
            let mut reads = 0;
            let watched = Watched(std::fs::File::open(&file.0).unwrap(), 0, |read| {
                reads = read;
                if read == 1 {
                    file.set_len(new_size);
                }
            });
            let result = hash_exactly(watched, size, &CancelToken::default());
            assert_eq!(result, Err(AppError::NotFound), "{new_size}");
            assert_eq!(reads, expected_reads, "{new_size}");
        }
    }

    #[test]
    fn cancelling_stops_the_reading() {
        let size = 100 * 1024 * 1024;
        let file = TempFile::sparse("cancelled", size);
        // In the middle of the file: the read under way is the last one.
        let token = CancelToken::new();
        let mut reads = 0;
        let watched = Watched(std::fs::File::open(&file.0).unwrap(), 0, |read| {
            reads = read;
            if read == 3 {
                token.cancel();
            }
        });
        assert_eq!(hash_exactly(watched, size, &token), Err(AppError::Cancelled));
        assert_eq!(reads, 3);
        // Before the start: even what would be refused is not looked at, as in `put_file`.
        let cancelled = futures_executor::block_on(v1_create_file_from_path(
            "not-a-pubky".into(),
            "nowhere".into(),
            "image/png".into(),
            token,
        ));
        assert_eq!(cancelled.unwrap_err(), AppError::Cancelled);
    }

    /// Peak resident memory over what the process held before, measured in a process of its own: the other tests of this
    /// one would count too. `v1_create_file` is measured after it, to show that the measurement sees a whole file.
    #[cfg(target_os = "linux")]
    #[test]
    fn hashing_100_mib_from_a_path_stays_under_8_mib() {
        const CHILD: &str = "V1_MEDIA_MEMORY_CHILD";
        const MIB: u64 = 1024;
        fn status_kib(field: &str) -> u64 {
            let status = std::fs::read_to_string("/proc/self/status").unwrap();
            let line = status.lines().find(|line| line.starts_with(field)).unwrap();
            line.split_whitespace().nth(1).unwrap().parse().unwrap()
        }
        if std::env::var_os(CHILD).is_none() {
            let name = "social_v1::tests::hashing_100_mib_from_a_path_stays_under_8_mib";
            let output = std::process::Command::new(std::env::current_exe().unwrap())
                .args([name, "--exact", "--test-threads=1", "--nocapture"])
                .env(CHILD, "1")
                .output()
                .unwrap();
            let stdout = String::from_utf8_lossy(&output.stdout);
            print!("{stdout}");
            assert!(
                output.status.success() && stdout.contains("MEDIA_MEMORY"),
                "{stdout}{}",
                String::from_utf8_lossy(&output.stderr)
            );
            return;
        }
        let size = 100 * 1024 * 1024;
        let file = TempFile::sparse("memory", size);
        // The crate's runtime and the code itself, loaded once whatever the size of the file.
        let small = TempFile::sparse("memory-warm-up", 3 * HASH_CHUNK as u64);
        from_path(OWNER, small.path(), "video/mp4").unwrap();
        let baseline = status_kib("VmRSS:");
        let streamed = from_path(OWNER, file.path(), "video/mp4").unwrap();
        let path_growth = status_kib("VmHWM:").saturating_sub(baseline);
        let bytes = std::fs::read(&file.0).unwrap();
        let whole = v1_create_file(OWNER.into(), bytes, "video/mp4".into()).unwrap();
        let bytes_growth = status_kib("VmHWM:").saturating_sub(baseline);
        println!(
            "MEDIA_MEMORY baseline_kib={baseline} path_growth_kib={path_growth} bytes_growth_kib={bytes_growth}"
        );
        assert_eq!(streamed.size, size);
        assert_eq!(fields(streamed), fields(whole));
        assert!(path_growth < 8 * MIB, "{path_growth} KiB");
        // Below the file's 100 MiB: resident memory is not counted to the page.
        assert!(bytes_growth >= 90 * MIB, "{bytes_growth} KiB");
    }
}
