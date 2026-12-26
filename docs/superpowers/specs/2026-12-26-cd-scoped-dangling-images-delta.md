# CD dangling image cleanup

The host inventory showed nine untagged images with zero container references. The existing repository-name filter cannot identify them. The snapshot does not establish a per-deploy growth rate.

- Label all four CD builds `io.trade.cd.managed=true`. Before transfer and on exit, prune only dangling images with this label, never all unused images. The first labeled deployment can require fresh transfers because labels affect the reuse fingerprint.
- For the nine pre-label IDs only, require a current dangling listing, no tags and no container references before non-forced removal. Missing candidates are a no-op. Retire this migration after verifying the host inventory.
- Preserve unrelated images, containers and all volumes, including `ev1-data`. Validate the remote cleanup with a Docker stub; measure actual recovery on the host, not by adding image sizes.
