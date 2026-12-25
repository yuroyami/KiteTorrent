// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent

/**
 * A part of the API that may still change or go in any release, without the notice that the rest gets.
 * Opt in where you use it: `@OptIn(ExperimentalKiteTorrentApi::class)`.
 */
@RequiresOptIn("This part of KiteTorrent may change or go in any release.", RequiresOptIn.Level.WARNING)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY, AnnotationTarget.TYPEALIAS, AnnotationTarget.CONSTRUCTOR)
public annotation class ExperimentalKiteTorrentApi

/**
 * It is public only because another module of KiteTorrent needs it. Do not use it: it is not part of the
 * API, and `api/` does not record it.
 */
@RequiresOptIn("This is only for the modules of KiteTorrent itself.", RequiresOptIn.Level.ERROR)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY, AnnotationTarget.TYPEALIAS, AnnotationTarget.CONSTRUCTOR)
public annotation class InternalKiteTorrentApi
