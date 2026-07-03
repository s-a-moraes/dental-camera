/**
 * Java 17 standalone host for the Fantronics USB endoscope.
 *
 * <p>Sub-packages:
 * <ul>
 *   <li>{@code app} — entry points (JavaFX GUI, headless CLI)</li>
 *   <li>{@code camera} — camera controller, frame saving, image enhancement</li>
 *   <li>{@code device} — USB transport and UPP protocol parser</li>
 *   <li>{@code server} — MJPEG-over-HTTP server</li>
 *   <li>{@code util} — utilities (rate-limited logging, etc.)</li>
 * </ul>
 */
package com.ortoviva.camera.dental;
