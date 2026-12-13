# Pinned virglrenderer revision for the shipped render server.
# Spike pin: main 9dd172116e7939ebb570b2b2f32633c968ca35e3 (1.3.0 predates
# the Android NDK shape; a re-pin needs recorded evidence, not preference).
VIRGL_REVISION=9dd172116e7939ebb570b2b2f32633c968ca35e3
VIRGL_TARBALL=virglrenderer-${VIRGL_REVISION}.tar.gz
VIRGL_TARBALL_SHA256=20dd70fd8f19655ace6290cb7cad4bc10ec7d9f1fc759e65fbf696a0b8ab9e42
VIRGL_TARBALL_URL=https://gitlab.freedesktop.org/virgc/virglrenderer/-/archive/${VIRGL_REVISION}/${VIRGL_TARBALL}
# Fetch fallback: the archive URL is bot-walled (Anubis) for non-browser
# clients and gitlab.freedesktop.org git-over-https demands auth, so the
# build script falls back to a rev-verified clone from freedesktop's
# anongit mirror (same history). The clone tree is content-identical to
# the archive; the tarball sha above remains the recorded fingerprint.
VIRGL_GIT_URL=https://anongit.freedesktop.org/git/virglrenderer.git
