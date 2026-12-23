package com.metallic.chiaki.cloudpadui.data

import coil.EventListener
import coil.request.ErrorResult
import coil.request.ImageRequest
import coil.request.SuccessResult
import java.util.Collections
import java.util.IdentityHashMap

/**
 * The app's image requests in flight (every Coil load goes through the one loader, ChiakiTvApp's). Game music
 * downloads wait for this to reach zero, so the artwork on screen gets the network first.
 * Counted per request object: Coil can cancel a request before it starts, which an up/down counter would get wrong.
 */
object ArtLoads : EventListener {
    private val running: MutableSet<ImageRequest> = Collections.synchronizedSet(Collections.newSetFromMap(IdentityHashMap()))

    val busy: Boolean get() = running.isNotEmpty()

    override fun onStart(request: ImageRequest) { running.add(request) }
    override fun onSuccess(request: ImageRequest, result: SuccessResult) { running.remove(request) }
    override fun onError(request: ImageRequest, result: ErrorResult) { running.remove(request) }
    override fun onCancel(request: ImageRequest) { running.remove(request) }
}
