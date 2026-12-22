// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 mp0rta and mqvpn contributors

package com.mqvpn.sdk.core.model

/**
 * What the server name of the running session resolved to. [address] is the
 * address the connection really uses, null before the first lookup is done;
 * [failed]: no network could resolve the name so far.
 */
data class ServerLookup(val address: String? = null, val failed: Boolean = false)
