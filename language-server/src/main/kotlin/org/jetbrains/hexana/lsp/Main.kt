package org.jetbrains.hexana.lsp

import java.io.BufferedOutputStream
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.PrintStream
import kotlin.system.exitProcess

/** Entry point: `--stdio` only; stdout carries protocol frames, logs go to stderr. */
fun main(args: Array<String>) {
    if (args.toList() != listOf("--stdio")) {
        System.err.println("Usage: hexana-language-server --stdio")
        exitProcess(2)
    }
    // Keep the real stdout for protocol frames and send anything else printed there to stderr.
    val protocolOut = BufferedOutputStream(FileOutputStream(FileDescriptor.out))
    System.setOut(PrintStream(FileOutputStream(FileDescriptor.err), true))
    val server = HexanaLanguageServer()
    HexanaLanguageServer.log("starting ${HexanaLanguageServer.SERVER_NAME} ${HexanaLanguageServer.serverVersion()}")
    val code = server.run(System.`in`, protocolOut)
    protocolOut.flush()
    exitProcess(code)
}
