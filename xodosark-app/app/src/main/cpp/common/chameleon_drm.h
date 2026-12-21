/* SPDX-License-Identifier: GPL-2.0-or-later */
/*
 * The fake DRM card chameleon-kernel serves, which libchameleon_udev.so lists
 * while chameleon-kernel runs (chameleon_evdev.h), and its two nodes, the
 * primary node cardN (CHAMELEON_DRM_PATH may name another path for it) and
 * the render node renderDM, the same device for programs that only render
 * and share buffers. libchameleon_udev.so shows their sysfs entries under
 * those numbers (shim/udev/sysfs.c).
 *
 * The numbers are those the kernel gives a first card (card0, renderD128),
 * unless the phone has DRM nodes of its own (a GPU driven through DRM, as on
 * Exynos phones): then the launcher picks the first free ones, as the kernel
 * numbers a second card, and passes them on in CHAMELEON_DRM_CARD and
 * CHAMELEON_DRM_RENDER. The phone's nodes stay its own: its GPU driver, under
 * Android's EGL and Vulkan, opens them.
 */
#ifndef CHAMELEON_DRM_H
#define CHAMELEON_DRM_H

#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>

struct cham_drm_nodes {
    unsigned card, render; /* minors */
    char card_name[16], card_path[32], render_name[16], render_path[32];
};

static struct cham_drm_nodes cham_drm_nodes_ __attribute__((unused));
static pthread_once_t cham_drm_nodes_once_ __attribute__((unused)) = PTHREAD_ONCE_INIT;

static inline unsigned cham_drm_number_(const char *var, unsigned dflt, unsigned lo, unsigned hi)
{
    const char *v = getenv(var);
    char *end;
    unsigned long n = v && *v ? strtoul(v, &end, 10) : dflt;
    return v && *v && (*end || n < lo || n > hi) ? dflt : (unsigned)n;
}

static inline void cham_drm_nodes_init_(void)
{
    struct cham_drm_nodes *n = &cham_drm_nodes_;
    n->card = cham_drm_number_("CHAMELEON_DRM_CARD", 0, 0, 63);
    n->render = cham_drm_number_("CHAMELEON_DRM_RENDER", 128, 128, 191);
    snprintf(n->card_name, sizeof n->card_name, "card%u", n->card);
    snprintf(n->card_path, sizeof n->card_path, "/dev/dri/card%u", n->card);
    snprintf(n->render_name, sizeof n->render_name, "renderD%u", n->render);
    snprintf(n->render_path, sizeof n->render_path, "/dev/dri/renderD%u", n->render);
}

/* The numbers are kept once the launcher's variables have been read. Until
 * then (a call made while a program is still starting, as one library's
 * constructor opening a file through another's preload, can find the
 * environment not there yet) the first card's numbers are used, and the
 * variables are read again on the next call. */
static const struct cham_drm_nodes cham_drm_nodes_first_ __attribute__((unused)) = {
    0, 128, "card0", "/dev/dri/card0", "renderD128", "/dev/dri/renderD128"};

static inline const struct cham_drm_nodes *cham_drm_nodes(void)
{
    if (!getenv("CHAMELEON_DRM_CARD") && !getenv("CHAMELEON_DRM_RENDER"))
        return &cham_drm_nodes_first_;
    pthread_once(&cham_drm_nodes_once_, cham_drm_nodes_init_);
    return &cham_drm_nodes_;
}

#define CHAM_DRM_NAME (cham_drm_nodes()->card_name)
#define CHAM_DRM_PATH (cham_drm_nodes()->card_path)
#define CHAM_DRM_MINOR (cham_drm_nodes()->card)
#define CHAM_RENDER_NAME (cham_drm_nodes()->render_name)
#define CHAM_RENDER_PATH (cham_drm_nodes()->render_path)
#define CHAM_RENDER_MINOR (cham_drm_nodes()->render)

#endif
