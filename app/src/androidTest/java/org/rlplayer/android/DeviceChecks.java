package org.rlplayer.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;

public final class DeviceChecks extends Instrumentation {
    private Bundle arguments;

    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        arguments = args;
        start();
    }

    @Override public void onStart() {
        if (arguments != null && "true".equals(arguments.getString("visual_review"))) {
            new VisualReview(this).run();
            return;
        }
        Bundle outcome = new Bundle();
        try {
            if (arguments != null && "1".equals(arguments.getString("playlist_picker"))) {
                outcome.putString("stream", "\nPASS: " + PlaylistPickerChecks.run(this) + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && "1".equals(arguments.getString("album_playback_order"))) {
                outcome.putString("stream", "\nPASS: " + AlbumPlaybackOrderChecks.run(this) + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && arguments.containsKey("retire_test_fixtures")) {
                outcome.putString("stream", "\nPASS: " + RetiredFixtureChecks.run(getTargetContext(),
                        arguments.getString("retire_test_fixtures"), arguments.getString("retire_test_fixtures_rows")) + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && arguments.containsKey("rlnet_layout")) {
                outcome.putString("stream", "\nPASS: " + RlNetFlowChecks.run(this, arguments) + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && arguments.containsKey("rlnet_phone_dsp")) {
                outcome.putString("stream", "\nPASS: " + RlNetPhoneDspChecks.run(getTargetContext()) + "\n");
                finish(Activity.RESULT_OK, outcome);
                return;
            }
            if (arguments != null && arguments.containsKey("rtanet_device")) {
                outcome.putString("stream", "\nPASS: " + RtaNetDeviceChecks.run(this, arguments) + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && arguments.containsKey("pc_library_handoff_match")) {
                outcome.putString("stream", "\nPASS: " + PcLibraryHandoffChecks.match() + "\n"
                        + PcLibraryHandoffChecks.callbackRace(this) + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && arguments.containsKey("pc_library_handoff_ui")) {
                outcome.putString("stream", "\nSKIP: Retired library handoff UI. Use rlnet_layout for current cast and remote controls.\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && arguments.containsKey("pc_handoff_base")) {
                outcome.putString("stream", "\nPASS: " + PcHandoffDeviceChecks.run(this,
                        arguments.getString("pc_handoff_base"), arguments.getString("pc_handoff_backend", "null")) + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && arguments.containsKey("cue_library")) {
                outcome.putString("stream", "\nPASS: " + CueLibraryChecks.run(this) + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && arguments.containsKey("cue_playback")) {
                outcome.putString("stream", "\nPASS: " + CuePlaybackChecks.run(this) + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && (arguments.containsKey("remote_mode_ui")
                    || arguments.containsKey("remote_library_media_ui") || arguments.containsKey("remote_lyrics_follow_ui")
                    || arguments.containsKey("remote_now_actions_ui")
                    || arguments.containsKey("remote_home_061")
                    || arguments.containsKey("remote_ui_legacy")
                    || arguments.containsKey("remote_catalog_ui") || arguments.containsKey("remote_live_readonly"))) {
                outcome.putString("stream", "\nPASS: " + RemoteModeUiChecks.run(this, arguments) + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && "1".equals(arguments.getString("ux_066"))) {
                outcome.putString("stream", "\nPASS: " + UxRegressionChecks.run(this) + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && arguments.containsKey("remote_mode_check")) {
                outcome.putString("stream", "\nPASS: " + RemoteModeChecks.run(this) + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && arguments.containsKey("remote_library_audio_contract")) {
                outcome.putString("stream", "\nPASS: " + RemoteLibraryAudioChecks.run() + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && arguments.containsKey("remote_link_fixture")) {
                outcome.putString("stream", "\nPASS: " + RemoteLinkedPlaybackChecks.run(this, arguments) + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && arguments.containsKey("tuning")) {
                outcome.putString("stream","\n"+TuningChecks.run(getTargetContext())+"\n");
                finish(Activity.RESULT_OK,outcome);return;
            }
            if (arguments != null && arguments.containsKey("analysis")) {
                outcome.putString("stream","\n"+AnalysisChecks.run(getTargetContext())+"\n");
                finish(Activity.RESULT_OK,outcome);return;
            }
            if (arguments != null && arguments.containsKey("loop")) {
                outcome.putString("stream", "\nREMOVED: loop selection cancelled\n");
                finish(Activity.RESULT_OK, outcome);
                return;
            }
            if (arguments != null && arguments.containsKey("reading")) {
                outcome.putString("stream","\n"+ReadingChecks.run(this)+"\n");
                finish(Activity.RESULT_OK,outcome);return;
            }
            if (arguments != null && arguments.containsKey("records")) {
                outcome.putString("stream","\n"+RecordsChecks.run(getTargetContext(),arguments.getString("records"))+"\n");
                finish(Activity.RESULT_OK,outcome);return;
            }
            if (arguments != null && arguments.containsKey("codec")) {
                outcome.putString("stream","\n"+CodecChecks.run(this)+"\n");
                finish(Activity.RESULT_OK,outcome);return;
            }
            if (arguments != null && arguments.containsKey("dst")) {
                outcome.putString("stream","\n"+DstChecks.run(getTargetContext())+"\n");
                finish(Activity.RESULT_OK,outcome);return;
            }
            if (arguments != null && arguments.containsKey("iso")) {
                outcome.putString("stream","\n"+DiscChecks.run(getTargetContext())+"\n");
                finish(Activity.RESULT_OK,outcome);return;
            }
            if (arguments != null && arguments.containsKey("advdsp")) {
                outcome.putString("stream","\n"+AdvancedDspChecks.run(getTargetContext())+"\n");
                finish(Activity.RESULT_OK,outcome);return;
            }
            if (arguments != null && arguments.containsKey("outpolicy")) {
                outcome.putString("stream","\n"+OutputChecks.run(this)+"\n");
                finish(Activity.RESULT_OK,outcome);return;
            }
            if (arguments != null && arguments.containsKey("writeback")) {
                outcome.putString("stream","\n"+WriteBackChecks.run(getTargetContext())+"\n");
                finish(Activity.RESULT_OK,outcome);return;
            }
            if (arguments != null && arguments.containsKey("capture")) {
                outcome.putString("stream","\n"+CaptureChecks.run(this,"wired".equals(arguments.getString("capture")))+"\n");
                finish(Activity.RESULT_OK,outcome);return;
            }
            if (arguments != null && arguments.containsKey("updater")) {
                outcome.putString("stream","\n"+UpdateChecks.run(getTargetContext())+"\n");
                finish(Activity.RESULT_OK,outcome);return;
            }
            if (arguments != null && arguments.containsKey("wire")) {
                outcome.putString("stream","\n"+DacWireChecks.run(getTargetContext(),arguments.getString("wire"),arguments.getString("wire_seconds"))+"\n");
                finish(Activity.RESULT_OK,outcome);return;
            }
            if (arguments != null && arguments.containsKey("model")) {
                outcome.putString("stream","\n"+LocalModelChecks.run(getTargetContext(),arguments.getString("model"))+"\n");
                finish(Activity.RESULT_OK,outcome);return;
            }
            if (arguments != null && arguments.containsKey("dacbank")) {
                outcome.putString("stream","\n"+DacBankChecks.run(this)+"\n");
                finish(Activity.RESULT_OK,outcome);return;
            }
            if (arguments != null && arguments.containsKey("dop_playback")) {
                outcome.putString("stream", "\nPASS: " + DopPlaybackChecks.run(this, arguments) + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && arguments.containsKey("batch_audio_export")) {
                outcome.putString("stream","\n"+BatchAudioExportChecks.run(getTargetContext())+"\n");
                finish(Activity.RESULT_OK,outcome);return;
            }
            if (arguments != null && arguments.containsKey("receive")) {
                outcome.putString("stream","\n"+ReceiveChecks.run(this)+"\n");
                finish(Activity.RESULT_OK,outcome);return;
            }
            if (arguments != null && arguments.containsKey("personalize")) {
                outcome.putString("stream","\n"+PersonalizationChecks.run(this,arguments.getString("personalize"))+"\n");
                finish(Activity.RESULT_OK,outcome);return;
            }
            if (arguments != null && arguments.containsKey("cloud_live")) {
                outcome.putString("stream","\n"+LiveCloudChecks.run(this,arguments.getString("cloud_live"))+"\n");
                finish(Activity.RESULT_OK,outcome);return;
            }
            if (arguments != null && arguments.containsKey("network_accounts")) {
                outcome.putString("stream","\nPASS: "+AccountChecks.run(this,arguments.getString("network_accounts"))+"\n");
                finish(Activity.RESULT_OK,outcome);return;
            }
            if (arguments != null && arguments.containsKey("network_folder_ui")) {
                outcome.putString("stream", "\nPASS: " + NetworkDirectoryChecks.run(this, arguments) + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && arguments.containsKey("replay_gain_filter")) {
                outcome.putString("stream", "\nPASS: " + ReplayGainFilterChecks.run(this) + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && arguments.containsKey("cue_track_source")) {
                outcome.putString("stream", "\nPASS: " + CueTrackSourceChecks.run(this) + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && arguments.containsKey("cue_dsf_export")) {
                outcome.putString("stream", "\nPASS: " + CueTrackSourceChecks.dsf(this) + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && arguments.containsKey("cue_presentation")) {
                outcome.putString("stream", "\nPASS: " + CuePresentationChecks.run(this) + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && arguments.containsKey("cue_cast_receiver")) {
                String states = org.rlplayer.android.cast.CastTransportObservationChecks.run();
                outcome.putString("stream", "\nPASS: " + CueCastChecks.run(this, arguments.getString("cue_cast_receiver"))
                        + "\n" + states + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && arguments.containsKey("shared_pcm_pace")) {
                outcome.putString("stream", "\nPASS: " + SharedPcmPaceChecks.run(this) + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && arguments.containsKey("shared_clock_recovery")) {
                outcome.putString("stream", "\nPASS: " + SharedPcmPaceChecks.run(this, arguments.getString("shared_clock_recovery"))
                        + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && arguments.containsKey("float_playback_check")) {
                outcome.putString("stream", "\nPASS: " + FloatPlaybackChecks.run(this) + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && arguments.containsKey("output_decode_profiles")) {
                outcome.putString("stream", "\nPASS: " + OutputDecodeProfileChecks.run(this) + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && arguments.containsKey("ordered_queue_transition")) {
                outcome.putString("stream", "\nPASS: " + AlbumTransitionChecks.ordered(this) + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && arguments.containsKey("adaptive_boundary")) {
                outcome.putString("stream", "\nPASS: " + AdaptiveBoundaryChecks.run(this) + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && arguments.containsKey("compressed_float_decode")) {
                outcome.putString("stream", "\nPASS: " + AlbumTransitionChecks.compressedFloat(this) + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && arguments.containsKey("usb_wake_lock")) {
                outcome.putString("stream", "\nPASS: " + UsbPlaybackChecks.run(this, arguments) + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && arguments.containsKey("usb_float_playback")) {
                outcome.putString("stream", "\nPASS: " + UsbPlaybackChecks.run(this, arguments) + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && arguments.containsKey("float_wave_check")) {
                outcome.putString("stream", "\nPASS: " + FloatWaveChecks.run(this) + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && arguments.containsKey("album_transition")) {
                outcome.putString("stream", "\nPASS: " + AlbumTransitionChecks.run(this) + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && (arguments.containsKey("lyrics_surfaces") || arguments.containsKey("media_card_lyrics")
                    || arguments.containsKey("lyrics_follow"))) {
                outcome.putString("stream", "\nPASS: " + LyricsSurfaceChecks.run(this, arguments) + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && arguments.containsKey("landscape_library_ui")) {
                outcome.putString("stream", "\nPASS: " + LibraryLandscapeUiChecks.run(this, arguments) + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && arguments.containsKey("screen_direction_ui")) {
                outcome.putString("stream", "\nPASS: " + OrientationUiChecks.run(this) + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && arguments.containsKey("remote_signal_ui")) {
                outcome.putString("stream", "\nPASS: " + RemoteSignalUiChecks.run(this, arguments) + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && arguments.containsKey("lyrics_empty_ui")) {
                outcome.putString("stream", "\nPASS: " + RealLyricsChecks.verifyEmptyUi(this, arguments) + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && arguments.containsKey("lyrics_qq_catalog")) {
                outcome.putString("stream", "\nPASS: " + RealLyricsChecks.verifyQqCatalog() + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && (arguments.containsKey("lyrics_real_follow") || arguments.containsKey("lyrics_real_sources"))) {
                outcome.putString("stream", "\nPASS: " + RealLyricsChecks.run(this, arguments) + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && arguments.containsKey("studio_dsd_source_ui")) {
                outcome.putString("stream", "\nPASS: " + StudioDsdSourceUiChecks.run(this, arguments) + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && arguments.containsKey("dsd_stream_live")) {
                outcome.putString("stream", "\nPASS: " + DsdStreamingChecks.run(this, arguments) + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && arguments.containsKey("dsd_source_1024")) {
                outcome.putString("stream", "\nPASS: " + DsdSource1024Checks.run(this, arguments) + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && arguments.containsKey("player_menu_checks")) {
                outcome.putString("stream", "\nPASS: " + PlayerMenuChecks.run(this, arguments) + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && arguments.containsKey("usb_access")) {
                outcome.putString("stream", "\nPASS: " + UsbAccessChecks.run(this) + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && arguments.containsKey("usb_hardware_volume")) {
                outcome.putString("stream", "\nPASS: " + UsbHardwareVolumeChecks.run(this,
                        arguments.getString("usb_hardware_volume")) + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && arguments.containsKey("zisan_studio_ui")) {
                outcome.putString("stream", "\nPASS: " + ZiSanStudioUiChecks.run(this, arguments) + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && arguments.containsKey("zisan_usb_check")) {
                outcome.putString("stream", "\nPASS: " + ZiSanUsbChecks.run(this, arguments) + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && arguments.containsKey("zisan_tf_playback")) {
                outcome.putString("stream", "\nPASS: " + ZiSanTfPlaybackChecks.run(this, arguments) + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && arguments.containsKey("usb_transport")) {
                outcome.putString("stream", "\nPASS: " + UsbTransportChecks.run(this, arguments) + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && arguments.containsKey("usb_payload_check")) {
                outcome.putString("stream", "\nPASS: " + UsbPayloadChecks.run(this) + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && (arguments.containsKey("usb_playback_check") || arguments.containsKey("usb_verified_format"))) {
                outcome.putString("stream", "\nPASS: " + UsbPlaybackChecks.run(this, arguments) + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && arguments.containsKey("cold_seek")) {
                String mode = arguments.getString("cold_seek", "precision");
                String result = "precision".equals(mode) ? ColdSeekChecks.precision(this)
                        : ColdSeekChecks.playback(this, "tf".equals(mode));
                outcome.putString("stream", "\nPASS: " + result + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && arguments.containsKey("adaptive_route_checks")) {
                outcome.putString("stream", "\nPASS: " + AdaptiveRouteChecks.run(this, arguments) + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && arguments.containsKey("eq_editor_check")) {
                outcome.putString("stream", "\nPASS: " + EqEditorChecks.run(this, arguments) + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && arguments.containsKey("mobile_refinement_check")) {
                outcome.putString("stream", "\nPASS: " + MobileRefinementChecks.run(this, arguments) + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && arguments.containsKey("ui_localization")) {
                outcome.putString("stream", "\nPASS: " + UiLocaleChecks.run(this, arguments) + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && arguments.containsKey("lyrics_portrait")) {
                String mode = arguments.getString("lyrics_portrait");
                String result;
                switch (mode) {
                    case "ui": result = LyricsPortraitChecks.ui(this, arguments); break;
                    case "live": result = LyricsPortraitChecks.live(this); break;
                    case "artist": result = LyricsPortraitChecks.artist(this, arguments.getString("portrait_name", "Eagles"),
                            "netease".equals(arguments.getString("portrait_source"))); break;
                    case "artist_ui": result = LyricsPortraitChecks.artistUi(this, arguments.getString("portrait_name", "Duca")); break;
                    case "saf": result = LyricsPortraitChecks.saf(this); break;
                    default: result = LyricsPortraitChecks.run(this); break;
                }
                outcome.putString("stream", "\nPASS: " + result + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && arguments.containsKey("tf_cover_library")) {
                outcome.putString("stream", "\nPASS: " + CoverPlaybackUiChecks.library(this) + "\n");
                finish(Activity.RESULT_OK, outcome);
                return;
            }
            if (arguments != null && arguments.containsKey("dsd_adpf_bitwise")) {
                String backend = arguments.getString("dsd_adpf_bitwise");
                outcome.putString("stream", "\nPASS: " + DspHintChecks.bitwise(this, backend,
                        "1".equals(arguments.getString("dsd_adpf_bitwise_require"))) + "\n");
                finish(Activity.RESULT_OK, outcome);
                return;
            }
            if (arguments != null && "1".equals(arguments.getString("media_choices_064"))) {
                outcome.putString("stream", "\nPASS: " + LocalArtworkUiChecks.run(this, false) + "\n");
                finish(Activity.RESULT_OK, outcome);
                return;
            }
            if (arguments != null && "1".equals(arguments.getString("cast_hardware_064"))) {
                outcome.putString("stream", "\nPASS: " + CastHardware064Checks.run(this) + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && "1".equals(arguments.getString("physical_remote_064"))) {
                outcome.putString("stream", "\nPASS: " + PhysicalRemote064Checks.run(this, arguments) + "\n");
                finish(Activity.RESULT_OK, outcome);
                return;
            }
            if (arguments != null && arguments.containsKey("landscape_playback_064")) {
                outcome.putString("stream", "\nPASS: " + LandscapePlayback064Checks.run(this, arguments.getString("landscape_playback_064")) + "\n");
                finish(Activity.RESULT_OK, outcome);
                return;
            }
            if (arguments != null && (arguments.containsKey("album_artwork_ui") || arguments.containsKey("local_media_locale_ui"))) {
                outcome.putString("stream", "\nPASS: " + LocalArtworkUiChecks.run(this, arguments.containsKey("album_artwork_ui")) + "\n");
                finish(Activity.RESULT_OK, outcome);
                return;
            }
            if (arguments != null && arguments.containsKey("tf_cover_ui")) {
                outcome.putString("stream", "\nPASS: " + CoverPlaybackUiChecks.run(this, arguments.getString("tf_cover_ui")) + "\n");
                finish(Activity.RESULT_OK, outcome);
                return;
            }
            if (arguments != null && arguments.containsKey("wav_library_upgrade_checks")) {
                outcome.putString("stream", "\nPASS: " + WavLibraryUpgradeChecks.run(this)
                        + "\nPASS: " + WaveAssetOffsetChecks.run(this) + "\n");
                finish(Activity.RESULT_OK, outcome);
                return;
            }
            if (arguments != null && arguments.containsKey("pc_remote_control_base")) {
                String evidence = PcRemoteControlChecks.run(arguments.getString("pc_remote_control_base"),
                        arguments.getString("pc_remote_control_a"), arguments.getString("pc_remote_control_b"));
                outcome.putString("stream", "\nPASS: " + evidence + "\n");
                finish(Activity.RESULT_OK, outcome);
                return;
            }
            if (arguments != null && arguments.containsKey("studio_cast_ui_check")) {
                outcome.putString("stream", "\nPASS: " + StudioCastUiChecks.run(this, arguments.getString("cast_renderer_url"),
                        arguments.getString("studio_cast_kind", "pcm")) + "\n");
                finish(Activity.RESULT_OK, outcome);
                return;
            }
            if (arguments != null && arguments.containsKey("studio_dsd_higher_check")) {
                outcome.putString("stream", "\nPASS: " + StudioModeChecks.remodulateHigher(this) + "\n");
                finish(Activity.RESULT_OK, outcome);
                return;
            }
            if (arguments != null && arguments.containsKey("studio_dsd_high_pcm_check")) {
                outcome.putString("stream", "\nPASS: " + StudioModeChecks.remodulateHighPcm(this) + "\n");
                finish(Activity.RESULT_OK, outcome);
                return;
            }
            if (arguments != null && arguments.containsKey("experience_ui")) {
                outcome.putString("stream", "\nPASS: " + ExperienceUiChecks.run(this, arguments.getString("experience_ui")) + "\n");
                finish(Activity.RESULT_OK, outcome);
                return;
            }
            if (arguments != null && arguments.containsKey("local_now_actions_ui")) {
                outcome.putString("stream", "\nPASS: " + ExperienceUiChecks.runCurrentTrack(this) + "\n");
                finish(Activity.RESULT_OK, outcome);
                return;
            }
            if (arguments != null && arguments.containsKey("headphone_catalog_check")) {
                outcome.putString("stream", "\nPASS: " + HeadphoneCatalogChecks.run(this) + "\n");
                finish(Activity.RESULT_OK, outcome);
                return;
            }
            if (arguments != null && arguments.containsKey("studio_dsp_040")) {
                outcome.putString("stream", "\nPASS: " + StudioDspChecks.run(this) + "\n");
                finish(Activity.RESULT_OK, outcome);
                return;
            }
            if (arguments != null && arguments.getString("metadata_checks") != null) {
                String mode = arguments.getString("metadata_checks");
                String evidence;
                switch (mode) {
                    case "real_library": evidence = RealLibraryAudit.run(getTargetContext(), arguments); break;
                    case "auto_cover": evidence = AutoMetadataChecks.run(this); break;
                    case "cover": evidence = MetadataCoverChecks.run(this); break;
                    case "cover_live": evidence = MetadataCoverChecks.live(this); break;
                    case "cover_source": evidence = MetadataCoverChecks.source(this, arguments); break;
                    case "cover_sidecar_scan": evidence = CoverSidecarScanChecks.run(this); break;
                    case "cover_tf": evidence = MetadataCoverChecks.tf(this); break;
                    case "live": evidence = MetadataChecks.live(this); break;
                    case "china": evidence = MetadataChinaChecks.fixed(); break;
                    case "china_live": evidence = MetadataChinaChecks.live(); break;
                    case "qq": evidence = MetadataQqPortraitChecks.run(this); break;
                    default: evidence = MetadataChecks.run(this); break;
                }
                outcome.putString("stream", "\nPASS: " + evidence + "\n");
                finish(Activity.RESULT_OK, outcome);
                return;
            }
            if (arguments != null && "1".equals(arguments.getString("cast_original_formats"))) {
                outcome.putString("stream", "\nPASS: " + CastFormatChecks.runOriginalFormats(this,
                        arguments.getString("cast_renderer_url")) + "\n");
                finish(Activity.RESULT_OK, outcome);
                return;
            }
            if (arguments != null && arguments.containsKey("cast_lan_ui")) {
                outcome.putString("stream", "\nPASS: " + CastFormatChecks.destinationUi(this,
                        arguments.getString("cast_lan_ui"), "1".equals(arguments.getString("cast_portrait"))) + "\n");
                finish(Activity.RESULT_OK, outcome); return;
            }
            if (arguments != null && "1".equals(arguments.getString("cast_format_checks"))) {
                outcome.putString("stream", "\nPASS: " + CastFormatChecks.run(this, arguments.getString("cast_renderer_url")) + "\n");
                finish(Activity.RESULT_OK, outcome);
                return;
            }
            if (arguments != null && "1".equals(arguments.getString("library_listening_checks"))) {
                outcome.putString("stream", "\nPASS: " + LibraryListeningChecks.run(this) + "\n");
                finish(Activity.RESULT_OK, outcome);
                return;
            }
            if (arguments != null && "1".equals(arguments.getString("compact_home_ui"))) {
                outcome.putString("stream", "\nPASS: " + CompactHomeUiChecks.run(this) + "\n");
                finish(Activity.RESULT_OK, outcome);
                return;
            }
            if (arguments != null && "1".equals(arguments.getString("signal_chain_check"))) {
                outcome.putString("stream", "\nPASS: " + SignalChainChecks.run(this, arguments) + "\n");
                finish(Activity.RESULT_OK, outcome);
                return;
            }
            if (arguments != null && "1".equals(arguments.getString("studio_listen_check"))) {
                outcome.putString("stream", "\nPASS: " + StudioListenChecks.run(this,
                        "1".equals(arguments.getString("studio_quick64"))) + "\n");
                finish(Activity.RESULT_OK, outcome);
                return;
            }
            if (arguments != null && "1".equals(arguments.getString("tf_listen_checks"))) {
                outcome.putString("stream", "\nPASS: "
                        + StreamingPlaybackChecks.runTf(this, arguments.getString("tf_listen_seconds"),
                                "1".equals(arguments.getString("tf_dsd_all")), arguments.getString("tf_dsd_full"),
                                arguments.getString("tf_dsd_start_timeout_seconds"),
                                "1".equals(arguments.getString("tf_expect_early_facts")),
                                "1".equals(arguments.getString("tf_dsd_finish_shortest"))) + "\n");
                finish(Activity.RESULT_OK, outcome);
                return;
            }
            if (arguments != null && "1".equals(arguments.getString("settings_navigation_check"))) {
                outcome.putString("stream", "\nPASS: " + SettingsNavigationChecks.run(this) + "\n");
                finish(Activity.RESULT_OK, outcome);
                return;
            }
            if (arguments != null && "1".equals(arguments.getString("studio_modes_check"))) {
                outcome.putString("stream", "\nPASS: " + StudioModeChecks.run(this,
                        "1".equals(arguments.getString("studio_capture"))) + "\n");
                finish(Activity.RESULT_OK, outcome);
                return;
            }
            if (arguments != null && "1".equals(arguments.getString("pcm1536_realtime"))) {
                outcome.putString("stream", "\nPASS: " + StreamingPlaybackChecks.checkPcm1536(this) + "\n");
                finish(Activity.RESULT_OK, outcome);
                return;
            }
            if (arguments != null && "1".equals(arguments.getString("stream_playback_checks"))) {
                outcome.putString("stream", "\nPASS: " + StreamingPlaybackChecks.run(this) + "\n");
                finish(Activity.RESULT_OK, outcome);
                return;
            }
            if (arguments != null && "1".equals(arguments.getString("tf_auto_check"))) {
                outcome.putString("stream", "\n" + TfReadChecks.runAuto(getTargetContext(),
                        arguments.getString("tf_expected_sha256")) + "\n");
                finish(Activity.RESULT_OK, outcome);
                return;
            }
            String libraryReport = arguments != null && "1".equals(arguments.getString("library_checks"))
                    ? LibraryPlaybackChecks.run(this) : "";
            localChecks();
            EqImportChecks.run(this);
            String high = arguments != null && "1".equals(arguments.getString("high_rate_checks"))
                    ? highRateChecks() : "";
            String gpu = arguments != null && "1".equals(arguments.getString("gpu_probe"))
                    ? "\nOPENCL: " + new org.json.JSONObject(NativeDsp.openClProbe()) : "";
            String gpuExact = arguments != null && "1".equals(arguments.getString("gpu_exact_checks"))
                    ? "\nPASS: " + gpuExactChecks() : "";
            String sink = arguments != null && "1".equals(arguments.getString("system_sink_checks"))
                    ? "\nANDROID AUDIO TRACK PROBE: " + systemSinkChecks() : "";
            String tf = arguments != null && "1".equals(arguments.getString("tf_read_check"))
                    ? "\n" + TfReadChecks.run(getTargetContext()) : "";
            String address = arguments == null ? null : arguments.getString("pc_address");
            if (address != null && !address.isEmpty()) {
                PcRemote pc = new PcRemote(address);
                pc.status();
                pc.queue();
            }
            outcome.putString("stream", "\nPASS: 16/24-bit WAV/FLAC PCM export, identical 2x/4x/8x PCM, truncated FLAC rejection, native Hi-Fi DSP/quantization/DSF/cancellation"
                    + "\nPASS: REW/AutoEQ PEQ and additive EQ preamp reach native DSP"
                    + (address == null || address.isEmpty() ? "" : ", PC status and queue reads")
                    + (high.isEmpty() ? "" : "\nPASS: " + high) + gpu + gpuExact + sink + tf
                    + (libraryReport.isEmpty() ? "" : "\nPASS: " + libraryReport) + "\n");
            finish(Activity.RESULT_OK, outcome);
        } catch (Throwable ex) {
            outcome.putString("stream", "\nFAIL: " + Log.getStackTraceString(ex));
            finish(Activity.RESULT_CANCELED, outcome);
        }
    }

    private String gpuExactChecks() throws Exception {
        Context context = getTargetContext();
        File directory = Files.createTempDirectory(context.getCacheDir().toPath(), "app-gpu-check-").toFile();
        try {
            LocalAudio engine = new LocalAudio(context.getContentResolver(), directory);
            Uri input = Uri.fromFile(fixture(directory, "check-16.wav"));
            String preset = "poly-sinc-short-lp";
            org.json.JSONObject gpu = new org.json.JSONObject().put("pcmBackend", "adreno");
            LocalAudio.Rendered cpu = engine.render(input, 176400, preset, new org.json.JSONObject().put("pcmBackend", "cpu"));
            LocalAudio.Rendered accelerated = engine.render(input, 176400, preset, gpu);
            require(accelerated.facts.getBoolean("usedGpu")
                    && accelerated.facts.getLong("gpuDispatchBlocks") > 0
                    && !accelerated.facts.getString("gpuDevice").isEmpty(), "real app-process Adreno dispatch");
            require(Arrays.equals(pcm(cpu.wav), pcm(accelerated.wav)), "CPU/GPU exported identical PCM");
            require(!cpu.facts.optBoolean("usedGpu"), "CPU preference control");
            LocalAudio.Rendered straight = engine.render(input, 0, preset, gpu);
            require(!straight.facts.optBoolean("usedGpu"), "1x no GPU dispatch");
            return "app-process Adreno CPU/GPU exact PCM, "
                    + accelerated.facts.getLong("gpuDispatchBlocks") + " dispatched blocks, 1x CPU fallback";
        } finally {
            File[] children = directory.listFiles();
            if (children != null) for (File file : children) file.delete();
            directory.delete();
        }
    }

    private String systemSinkChecks() {
        StringBuilder result = new StringBuilder("no samples played");
        for (int rate : new int[]{44100, 96000, 192000, 384000, 768000, 1536000}) {
            result.append("; ").append(rate).append(" Hz stereo/16: ");
            try {
                PcmTrackOutput.requireSystemFormat(rate, 2, 16);
                result.append("AudioTrack accepted this format");
            } catch (IOException denied) {
                result.append("unsupported; available offline when native filter validated");
            }
        }
        return result.toString();
    }

    private String highRateChecks() throws Exception {
        Context target = getTargetContext();
        File directory = Files.createTempDirectory(target.getCacheDir().toPath(), "high-rate-check-").toFile();
        try {
            LocalAudio engine = new LocalAudio(target.getContentResolver(), directory);
            for (int bits : new int[]{16, 24}) {
                File wav = fixture(directory, "check-" + bits + ".wav");
                File flac = fixture(directory, "check-" + bits + ".flac");
                LocalAudio.PcmSource format = engine.sourcePcm(Uri.fromFile(wav));
                require(format != null && format.bits == bits && format.frames > 0, "source metadata without decoding");
                for (int multiple : new int[]{16, 32}) {
                    int rate = format.rate * multiple;
                    String[] available = NativeDsp.supportedPresetNamesForRates(format.rate, rate);
                    require(available.length > 0, "native validation exposes " + rate + " Hz");
                    String preset = Arrays.asList(available).contains("poly-sinc-short-lp") ? "poly-sinc-short-lp" : available[0];
                    org.json.JSONObject preview = new org.json.JSONObject(NativeDsp.pcmFilterInfo(format.rate, rate, format.channels,
                            bits, preset, 1024));
                    org.json.JSONObject effects = new org.json.JSONObject().put("taps", 1024);
                    LocalAudio.Rendered result = engine.render(Uri.fromFile(wav), rate, preset, effects);
                    LocalAudio.Rendered lossless = engine.render(Uri.fromFile(flac), rate, preset, effects);
                    try {
                        require(result.facts.getInt("outputRate") == rate && result.facts.getInt("requestedTaps") == 1024,
                                "no 16x/32x fallback and taps enter the render");
                        require(preview.getBoolean("plannedOnly") && !result.facts.getBoolean("plannedOnly"),
                                "plan and actual distinguish execution");
                        require(preview.getLong("coefficientCount") == result.facts.getLong("coefficientCount"),
                                "reported coefficient count matches planned design");
                        require(Arrays.equals(pcm(result.wav), pcm(lossless.wav)), "high-rate WAV and FLAC lossless samples agree");
                    } finally { result.wav.delete(); lossless.wav.delete(); }
                }
                int mask = LocalAudio.dsdExportMask(format.rate, format.channels);
                require((mask & 31) == 31, "five verified DSF rates");
                for (int multiple : new int[]{64, 128, 256, 512, 1024}) {
                    LocalAudio.Rendered output = engine.renderDsd(Uri.fromFile(wav), multiple);
                    try (RandomAccessFile file = new RandomAccessFile(output.wav, "r")) {
                        require(file.readInt() == 0x44534420, "DSF file marker");
                        require(output.facts.getInt("dsdRate") == format.rate * multiple
                                && output.facts.getInt("dsdLevel") == multiple
                                && output.facts.getLong("fileBytes") == output.wav.length(), "DSF size and rate match actual file");
                    } finally { output.wav.delete(); }
                }
            }
            long under = LocalAudio.outputBytesFloor(10_000_000, 48000, 1536000, 2, 32, 0);
            long over = LocalAudio.outputBytesFloor(20_000_000, 48000, 1536000, 2, 32, 0);
            require(under < LocalAudio.MAX_RIFF_BYTES && over > LocalAudio.MAX_RIFF_BYTES, "64-bit RIFF capacity boundary");
            return "16x/32x PCM format and runtime filter facts, DSD64–1024 DSF, RIFF capacity boundary";
        } finally {
            File[] children = directory.listFiles();
            if (children != null) for (File file : children) file.delete();
            directory.delete();
        }
    }

    private void localChecks() throws Exception {
        Context target = getTargetContext();
        File directory = Files.createTempDirectory(target.getCacheDir().toPath(), "device-check-").toFile();
        try {
            LocalAudio engine = new LocalAudio(target.getContentResolver(), directory);
            require(NativeDsp.presetNames().length > 0, "native catalog returned");
            String[] available = NativeDsp.supportedPresetNames();
            require(available.length > 0, "at least one usable preset");
            String[] exact = NativeDsp.exactPresetNames();
            require(exact.length > 0 && Arrays.asList(available).containsAll(Arrays.asList(exact)), "preset classifications");
            checkPcm(directory, engine, 16, 44100);
            checkPcm(directory, engine, 24, 48000);
            NativeHifiChecks.run(directory, engine);
            File truncated = new File(directory, "truncated.flac");
            byte[] high = Files.readAllBytes(new File(directory, "check-24.flac").toPath());
            Files.write(truncated.toPath(), Arrays.copyOf(high, high.length - 500));
            try {
                engine.render(Uri.fromFile(truncated), 0, "");
                throw new AssertionError("Truncated FLAC must not silently succeed");
            } catch (IOException ex) {
                require(ex.getMessage() != null && ex.getMessage().contains("FLAC"), "explicit decode failure");
            }
        } finally {
            File[] children = directory.listFiles();
            if (children != null) for (File file : children) file.delete();
            directory.delete();
        }
    }

    private void checkPcm(File directory, LocalAudio engine, int bits, int sourceRate) throws Exception {
        File wav = fixture(directory, "check-" + bits + ".wav");
        File flac = fixture(directory, "check-" + bits + ".flac");
        require(engine.sourceRate(Uri.fromFile(wav)) == sourceRate
                && engine.sourceRate(Uri.fromFile(flac)) == sourceRate, "input rate for family selection");
        LocalAudio.Rendered nativeWav = engine.render(Uri.fromFile(wav), 0, "");
        LocalAudio.Rendered decodedFlac = engine.render(Uri.fromFile(flac), 0, "");
        require(nativeWav.facts.getInt("bits") == bits && decodedFlac.facts.getInt("bits") == bits,
                "original bit depth on both PCM paths");
        require(decodedFlac.flacBits == bits && nativeWav.flacBits == 0, "decoder evidence");
        File export = new File(directory, "export-" + bits + ".wav");
        engine.export(decodedFlac.wav, Uri.fromFile(export));
        byte[] source = pcm(wav);
        if (bits == 24) {
            boolean hasNonZeroLowByte = false;
            for (int i = 0; i < source.length; i += 3) hasNonZeroLowByte |= source[i] != 0;
            require(hasNonZeroLowByte, "24-bit test fixture exercises the low byte");
        }
        require(Arrays.equals(source, pcm(nativeWav.wav)) && Arrays.equals(source, pcm(export)),
                "exported samples equal source WAV samples with no bit-depth conversion");
        for (int multiplier : new int[]{2, 4, 8}) {
            int rate = sourceRate * multiplier;
            String[] available = NativeDsp.supportedPresetNamesForRate(rate);
            String[] exact = NativeDsp.exactPresetNamesForRate(rate);
            require(available.length > 0, "available presets at " + rate);
            require(Arrays.asList(available).containsAll(Arrays.asList(exact)), "per-rate classification at " + rate);
            String preset = exact.length == 0 ? available[0] : exact[0];
            LocalAudio.Rendered upsampledWav = engine.render(Uri.fromFile(wav), rate, preset);
            LocalAudio.Rendered upsampledFlac = engine.render(Uri.fromFile(flac), rate, preset);
            require(upsampledFlac.facts.getInt("outputRate") == rate, multiplier + "x output rate");
            require(Arrays.equals(pcm(upsampledWav.wav), pcm(upsampledFlac.wav)), multiplier + "x PCM streams match");
        }
    }

    private File fixture(File directory, String name) throws IOException {
        File file = new File(directory, name);
        try (InputStream in = getContext().getAssets().open(name)) {
            Files.copy(in, file.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
        return file;
    }

    private static byte[] pcm(File wav) throws IOException {
        try (RandomAccessFile in = new RandomAccessFile(wav, "r")) {
            in.seek(12);
            while (in.getFilePointer() + 8 <= in.length()) {
                int id = in.readInt();
                int size = Integer.reverseBytes(in.readInt());
                if (id == 0x64617461) {
                    byte[] data = new byte[size];
                    in.readFully(data);
                    return data;
                }
                in.seek(in.getFilePointer() + size + (size & 1));
            }
        }
        throw new IOException("Missing WAV data chunk: " + wav);
    }

    private static void require(boolean value, String description) {
        if (!value) throw new AssertionError(description);
    }
}
