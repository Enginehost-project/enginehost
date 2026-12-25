# Forgejo artifact upload action

Official Forgejo patched v4 distribution from
https://code.forgejo.org/forgejo/upload-artifact.git, upstream commit
`16871d9e8cfcf27ff31822cac382bbb5450f1e1e` (v4 ref, commit message
"v4.3.1: disable GHES check"). Retrieved using official HTTPS Git, not a
third-party mirror. The upstream commit is unsigned; pinning and the
following exact verified source hashes are the applicable provenance
and integrity checks, not a claim of a signed release.

Only the entrypoint metadata, MIT license, and exact prebuilt native
Node20 distribution are vendored. No modified action code.

| File | SHA256 |
|---|---|
| action.yml | a268a12ef879ff03b64aad08321bcbaaf0c752d75c4bee4c5b32899b8cf6019a |
| LICENSE | 3e855ffa704114a51628ef8f0bf3aeb41728adf9d9070e263bf58aa5640b0eb5 |
| dist/upload/index.js | 806648fb99b0bf1af67883ab32472fb6012883a91c5859d9c63f33edfc18c409 |

The native bundle uses the runner-provided ACTIONS_RUNTIME_TOKEN and
ACTIONS_RESULTS_URL and disables the GitHub Enterprise server check.
The workflow must use local action syntax and explicit output files,
must not supply a personal token, and must fail when files are missing.
No outbound access to the upstream action host is required at runtime.
