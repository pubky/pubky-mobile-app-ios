//! Pure 0.x → social v1 migration transforms exposed to Swift through UniFFI (`pubky-social-specs/migrator`).
//!
//! Mirrors `pubky-social-specs`'s `src/wasm.rs` so the iOS migration engine (P2.3) runs the exact same transform
//! revision, skip categories, blob-hash dedup and object-read checks as `pubky-social-migrator` on the web.

use crate::SpecsError;
use pubky_social_specs::{
    migrate::{MigrationCtx, TRANSFORM_REV},
    resolve_deref, stable_id,
    traits::HashId,
    PubkyId as SocialPubkyId, PubkySocialFile, PubkySocialObject, StableId, PROTOCOL,
};
use std::sync::{Arc, Mutex};

/// Current migration transform revision (matches `SOCIAL_MIGRATION_TRANSFORM_REV` on the web).
#[uniffi::export]
pub fn v1_transform_rev() -> u32 {
    TRANSFORM_REV
}

/// One write produced by migrating a 0.x object: `path` is `/`-prefixed and owner-relative, `url` is `pubky://…`.
/// For `migrate_blob_destination`, `bytes` is empty because the caller already holds the blob bytes.
#[derive(Debug, Clone, uniffi::Record)]
pub struct V1MigrationWrite {
    pub path: String,
    pub url: String,
    pub bytes: Vec<u8>,
}

/// Outcome of migrating one 0.x object or blob path.
#[derive(Debug, Clone, uniffi::Enum)]
pub enum V1MigrationOutcome {
    Migrated {
        writes: Vec<V1MigrationWrite>,
        dropped: Vec<String>,
    },
    Skipped {
        category: String,
        note: Option<String>,
    },
}

/// Deduplication key of an owner-relative 0.x path (`pubky_social_specs::stable_id`).
#[derive(Debug, Clone, uniffi::Enum)]
pub enum V1StableKey {
    Key { key: String },
    NeedsDeref { tsid: String },
}

/// Stateful per-run migration context holding what the 0.x `files/` objects read so far say about names, blobs and
/// extensions. Feed `files/` entries first, then everything else (posts, tags, profile, blobs, …).
#[derive(uniffi::Object)]
pub struct V1Migration {
    ctx: Mutex<MigrationCtx>,
}

/// Starts a migration transform context for `owner`.
#[uniffi::export]
pub fn v1_create_migration(owner: String) -> Result<Arc<V1Migration>, SpecsError> {
    let owner_id = SocialPubkyId::try_from(owner.as_str()).map_err(SpecsError::from)?;
    Ok(Arc::new(V1Migration { ctx: Mutex::new(MigrationCtx::new(owner_id)) }))
}

#[uniffi::export]
impl V1Migration {
    /// Transforms one 0.x object by its owner-relative path or full `pubky://` URL. A 0.x File object records its
    /// metadata in the context and returns `Migrated` with zero writes, so walk `files/` before posts, profile, tags
    /// and blobs.
    pub fn migrate_object(&self, v0_path: String, bytes: Vec<u8>) -> V1MigrationOutcome {
        let mut ctx = self.ctx.lock().expect("V1Migration lock poisoned");
        let owner = ctx.owner().to_string();
        match ctx.migrate(&v0_path, &bytes) {
            Ok(migrated) => V1MigrationOutcome::Migrated {
                writes: migrated
                    .writes
                    .into_iter()
                    .map(|(rel_path, write_bytes)| {
                        let path = if rel_path.starts_with('/') {
                            rel_path
                        } else {
                            format!("/{rel_path}")
                        };
                        let url = [PROTOCOL, &owner, &path].concat();
                        V1MigrationWrite { path, url, bytes: write_bytes }
                    })
                    .collect(),
                dropped: migrated.dropped.iter().map(ToString::to_string).collect(),
            },
            Err(skipped) => V1MigrationOutcome::Skipped {
                category: skipped.skip.as_str().to_string(),
                note: skipped.note,
            },
        }
    }

    /// Computes the v1 destination path/URL of a 0.x blob from its path, byte size and BLAKE3 media hash without
    /// copying the blob bytes across FFI. The returned write carries empty `bytes`; the caller PUTs its own bytes at
    /// `url`.
    pub fn migrate_blob_destination(
        &self,
        v0_path: String,
        size: u64,
        hash: String,
    ) -> V1MigrationOutcome {
        let ctx = self.ctx.lock().expect("V1Migration lock poisoned");
        let owner = ctx.owner().to_string();
        match ctx.blob_destination(&v0_path, size, &hash) {
            Ok(rel_path) => {
                let path = if rel_path.starts_with('/') {
                    rel_path
                } else {
                    format!("/{rel_path}")
                };
                let url = [PROTOCOL, &owner, &path].concat();
                V1MigrationOutcome::Migrated {
                    writes: vec![V1MigrationWrite { path, url, bytes: vec![] }],
                    dropped: vec![],
                }
            }
            Err(skipped) => V1MigrationOutcome::Skipped {
                category: skipped.skip.as_str().to_string(),
                note: skipped.note,
            },
        }
    }
}

/// Computes the 26-char Crockford BLAKE3 media hash of `bytes`, matching `PubkySocialFile::create_id`.
#[uniffi::export]
pub fn v1_hash_bytes(bytes: Vec<u8>) -> String {
    PubkySocialFile(bytes).create_id()
}

/// Whether `bytes` stored at `url` decode cleanly through `PubkySocialObject::from_uri_owned`.
#[uniffi::export]
pub fn v1_reads_object(url: String, bytes: Vec<u8>) -> bool {
    PubkySocialObject::from_uri_owned(&url, bytes).is_ok()
}

/// Deduplication key of an owner-relative 0.x path (`pubky_social_specs::stable_id`).
#[uniffi::export]
pub fn v1_stable_key(owner_relative_path: String) -> Option<V1StableKey> {
    match stable_id(&owner_relative_path) {
        Some(StableId::Key(key)) => Some(V1StableKey::Key { key }),
        Some(StableId::NeedsDeref { tsid }) => Some(V1StableKey::NeedsDeref { tsid }),
        None => None,
    }
}

/// Media key of the blob a 0.x File object's `src` names (`pubky_social_specs::resolve_deref`).
#[uniffi::export]
pub fn v1_legacy_media_key(v0_file_src: String) -> Option<String> {
    resolve_deref("", &v0_file_src)
}

#[cfg(test)]
mod tests {
    use super::*;

    const OWNER: &str = "h3trkwbj8p4df99xid7tq955eu6s54zhgh5yrigmttz3soz5g7cy";
    const OTHER: &str = "ihgjy51fdnaingcp8rum1omfzd6p8bhm7usune41grd97dho5cwy";

    #[test]
    fn transform_rev_matches_web_pin() {
        assert_eq!(v1_transform_rev(), 4);
    }

    #[test]
    fn migrates_v0_file_blob_post_and_profile_end_to_end() {
        let migration = v1_create_migration(OWNER.into()).unwrap();
        let blob_bytes = vec![1u8, 2u8];
        let hash = v1_hash_bytes(blob_bytes.clone());
        assert_eq!(hash, "PZBQ010FF079VVZPQG1RNFN6DR");

        let file_id = "0035Q2WK2N3QG";
        let file_json = serde_json::json!({
            "name": "photo.png",
            "created_at": 1_789_504_886_490_000i64,
            "src": format!("pubky://{OWNER}/pub/pubky.app/blobs/{hash}"),
            "content_type": "image/png",
            "size": 2
        })
        .to_string();

        // 1. Feed v0 File first: recorded in context, zero writes.
        match migration.migrate_object(
            format!("/pub/pubky.app/files/{file_id}"),
            file_json.into_bytes(),
        ) {
            V1MigrationOutcome::Migrated { writes, dropped } => {
                assert!(writes.is_empty());
                assert!(dropped.is_empty());
            }
            V1MigrationOutcome::Skipped { category, note } => {
                panic!("unexpected skip: {category} ({note:?})")
            }
        }

        // 2. Blob destination resolves to files/{hash}.png.
        match migration.migrate_blob_destination(
            format!("/pub/pubky.app/blobs/{hash}"),
            blob_bytes.len() as u64,
            hash.clone(),
        ) {
            V1MigrationOutcome::Migrated { writes, dropped } => {
                assert_eq!(writes.len(), 1);
                assert_eq!(writes[0].path, format!("/pub/social/v1/files/{hash}.png"));
                assert_eq!(writes[0].url, format!("pubky://{OWNER}/pub/social/v1/files/{hash}.png"));
                assert!(writes[0].bytes.is_empty());
                assert!(dropped.is_empty());
            }
            V1MigrationOutcome::Skipped { category, note } => {
                panic!("unexpected skip: {category} ({note:?})")
            }
        }

        // 3. Post referencing the v0 File rewrites attachment to v1 files/{hash}.png with original name.
        let post_id = "0035Q4D3H1SF0";
        let post_json = serde_json::json!({
            "content": "hello",
            "kind": "image",
            "parent": null,
            "embed": null,
            "attachments": [format!("pubky://{OWNER}/pub/pubky.app/files/{file_id}")]
        })
        .to_string();
        match migration.migrate_object(
            format!("/pub/pubky.app/posts/{post_id}"),
            post_json.into_bytes(),
        ) {
            V1MigrationOutcome::Migrated { writes, dropped } => {
                assert_eq!(writes.len(), 1);
                assert_eq!(writes[0].path, format!("/pub/social/v1/posts/{post_id}/{post_id}.json"));
                assert!(v1_reads_object(writes[0].url.clone(), writes[0].bytes.clone()));
                let val: serde_json::Value = serde_json::from_slice(&writes[0].bytes).unwrap();
                assert_eq!(
                    val["attachments"][0]["uri"],
                    format!("pubky://{OWNER}/pub/social/v1/files/{hash}.png")
                );
                assert_eq!(val["attachments"][0]["name"], "photo.png");
                assert!(dropped.is_empty());
            }
            V1MigrationOutcome::Skipped { category, note } => {
                panic!("unexpected skip: {category} ({note:?})")
            }
        }

        // 4. Follow and malformed JSON skip check.
        let follow_json = serde_json::json!({ "created_at": 1_789_504_886_490_000i64 }).to_string();
        match migration.migrate_object(
            format!("/pub/pubky.app/follows/{OTHER}"),
            follow_json.into_bytes(),
        ) {
            V1MigrationOutcome::Migrated { writes, .. } => {
                assert_eq!(writes.len(), 1);
                assert_eq!(writes[0].path, format!("/pub/social/v1/follows/{OTHER}.json"));
                assert!(v1_reads_object(writes[0].url.clone(), writes[0].bytes.clone()));
            }
            V1MigrationOutcome::Skipped { category, note } => {
                panic!("unexpected skip: {category} ({note:?})")
            }
        }

        match migration.migrate_object(
            format!("/pub/pubky.app/posts/{post_id}"),
            b"{not json".to_vec(),
        ) {
            V1MigrationOutcome::Skipped { category, .. } => assert_eq!(category, "malformed"),
            V1MigrationOutcome::Migrated { .. } => panic!("malformed JSON must skip"),
        }
    }

    #[test]
    fn stable_key_and_legacy_media_key_work() {
        assert!(matches!(
            v1_stable_key(format!("/pub/pubky.app/posts/0035Q4D3H1SF0")),
            Some(V1StableKey::Key { .. })
        ));
        assert!(matches!(
            v1_stable_key("/pub/pubky.app/files/0035Q2WK2N3QG".into()),
            Some(V1StableKey::NeedsDeref { tsid }) if tsid == "0035Q2WK2N3QG"
        ));
        let key = v1_legacy_media_key(format!(
            "pubky://{OWNER}/pub/pubky.app/blobs/PZBQ010FF079VVZPQG1RNFN6DR"
        ));
        assert!(key.is_some());
    }
}
