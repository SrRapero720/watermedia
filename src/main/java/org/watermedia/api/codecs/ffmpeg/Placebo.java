package org.watermedia.api.codecs.ffmpeg;

import org.watermedia.WaterMedia;
import org.watermedia.natives.ffmpeg.avfilter.AVBufferSrcParameters;
import org.watermedia.natives.ffmpeg.avfilter.AVFilterContext;
import org.watermedia.natives.ffmpeg.avfilter.AVFilterGraph;
import org.watermedia.natives.ffmpeg.avutil.AVBufferRef;
import org.watermedia.natives.ffmpeg.avutil.AVFrame;
import org.watermedia.natives.ffmpeg.avutil.AVRational;
import org.watermedia.natives.ffmpeg.global.avfilter;
import org.watermedia.tools.DataTool;
import org.watermedia.tools.FFTool;

import static org.watermedia.natives.ffmpeg.global.avutil.AV_PIX_FMT_VULKAN;
import static org.watermedia.natives.ffmpeg.global.avutil.av_buffer_ref;
import static org.watermedia.natives.ffmpeg.global.avutil.av_free;
import static org.watermedia.natives.ffmpeg.global.avutil.av_q2d;

// RUNS DECODED VULKAN FRAMES THROUGH A buffer -> libplacebo -> buffersink GRAPH OVER ONE DECODER POOL: THEY LEAVE CROPPED AS
// RGBA IN SDR BT.709 (HDR TONE-MAPPED, OTHER PRIMARIES GAMUT-MAPPED), FOR THE ENGINE TO SCALE. ONE THREAD AT A TIME
final class Placebo {
    // NO deinterlace: WITH IT, av_buffersink_get_frame NEVER RETURNS ONCE AN INTERLACED FRAME ENTERS (FFMPEG 9.0.2, LIBPLACEBO 7.387)
    private static final String OPTIONS = "format=rgba:color_primaries=bt709:color_trc=bt709";

    private final AVFilterGraph graph;
    private final AVFilterContext source;
    private final AVFilterContext sink;
    final long pool;       // THE DECODER POOL THE GRAPH TAKES FRAMES FROM
    final VkPool output = new VkPool(); // THE POOL OF THE FRAMES IT SENDS
    final double timeBase; // SECONDS PER pts TICK OF THE FRAMES IT SENDS (LIBPLACEBO MAY REFINE THE INPUT'S)

    private Placebo(final AVFilterGraph graph, final AVFilterContext source, final AVFilterContext sink, final long pool) {
        this.graph = graph;
        this.source = source;
        this.sink = sink;
        this.pool = pool;
        this.timeBase = av_q2d(avfilter.av_buffersink_get_time_base(sink));
    }

    // BUILDS THE GRAPH FOR THE POOL OF THE FRAME, OR THROWS NAMING THE STEP FFMPEG REFUSED
    static Placebo open(final AVFrame frame, final AVBufferRef device, final AVRational timeBase) {
        final AVFilterGraph graph = avfilter.avfilter_graph_alloc();
        if (FFTool.isNull(graph)) throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_FFDEC_PLACEBO_GRAPH) + "Failed to allocate the libplacebo graph");
        // A CUSTOM FFMPEG MAY LACK THE FILTER
        for (final String name: new String[] { "buffer", "libplacebo", "buffersink" }) if (FFTool.isNull(avfilter.avfilter_get_by_name(name))) {
            avfilter.avfilter_graph_free(graph);
            throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_FFDEC_PLACEBO_MISSING) + "Failed to run libplacebo, this FFmpeg has no " + name + " filter");
        }
        final AVFilterContext source = avfilter.avfilter_graph_alloc_filter(graph, avfilter.avfilter_get_by_name("buffer"), "in");
        final AVFilterContext placebo = avfilter.avfilter_graph_alloc_filter(graph, avfilter.avfilter_get_by_name("libplacebo"), "placebo");
        final AVFilterContext sink = avfilter.avfilter_graph_alloc_filter(graph, avfilter.avfilter_get_by_name("buffersink"), "out");
        final AVBufferSrcParameters parameters = avfilter.av_buffersrc_parameters_alloc();
        if (FFTool.isNull(source) || FFTool.isNull(placebo) || FFTool.isNull(sink) || FFTool.isNull(parameters)) {
            av_free(parameters);
            avfilter.avfilter_graph_free(graph);
            throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_FFDEC_PLACEBO_ALLOC) + "Failed to allocate the libplacebo filters");
        }
        placebo.hw_device_ctx(av_buffer_ref(device)); // THE FILTER OWNS THIS REFERENCE AND FREES IT WITH THE GRAPH
        // THE PARAMETERS TAKE THEIR OWN REFERENCE TO THE POOL
        parameters.format(AV_PIX_FMT_VULKAN).width(frame.width()).height(frame.height()).time_base(timeBase)
                .sample_aspect_ratio(frame.sample_aspect_ratio()).hw_frames_ctx(frame.hw_frames_ctx())
                .color_space(frame.colorspace()).color_range(frame.color_range());
        int result = avfilter.av_buffersrc_parameters_set(source, parameters);
        av_free(parameters);
        String step = "buffer";
        if (result >= 0) result = avfilter.avfilter_init_str(source, (String) null);
        if (result >= 0) {
            step = "libplacebo";
            result = avfilter.avfilter_init_str(placebo, OPTIONS);
        }
        if (result >= 0) {
            step = "buffersink";
            result = avfilter.avfilter_init_str(sink, (String) null);
        }
        if (result >= 0) result = avfilter.avfilter_link(source, 0, placebo, 0);
        if (result >= 0) result = avfilter.avfilter_link(placebo, 0, sink, 0);
        if (result >= 0) {
            step = "graph";
            result = avfilter.avfilter_graph_config(graph, null);
        }
        if (result >= 0) return new Placebo(graph, source, sink, frame.hw_frames_ctx().data().address());
        avfilter.avfilter_graph_free(graph);
        throw new IllegalStateException(DataTool.errCode(WaterMedia.ERR_FFDEC_PLACEBO) + "Failed to run the libplacebo " + step + ": " + FFTool.error(result));
    }

    // HANDS A DECODED FRAME TO THE GRAPH, TAKING ITS REFERENCE (THE FRAME STAYS UNTOUCHED ON FAILURE); NULL FLUSHES IT
    int push(final AVFrame frame) {
        return avfilter.av_buffersrc_add_frame_flags(this.source, frame, 0);
    }

    // PULLS THE NEXT RGBA FRAME, OR RETURNS EAGAIN WHILE THE GRAPH WAITS FOR INPUT AND EOF ONCE FLUSHED
    int pull(final AVFrame into) {
        return avfilter.av_buffersink_get_frame(this.sink, into);
    }

    void close() {
        this.output.close();
        avfilter.avfilter_graph_free(this.graph);
    }
}
