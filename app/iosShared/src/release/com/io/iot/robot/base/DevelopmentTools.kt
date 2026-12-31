package com.io.iot.robot.base

import com.io.iot.robot.base.presentation.common.PairingInput

/** 公開用のビルドは、開発用の入力欄も、localhost への接続も持たない。 */
internal const val ALLOW_DEVELOPMENT_ADDRESS = false
internal val developmentPaste: PairingInput? = null
