package interloper.io.triliumgo.sync

import java.security.SecureRandom

/** Random ids in Trilium's format: 12 characters from 0-9A-Za-z. */
public object EntityIds {
    private const val CHARS = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
    private val random = SecureRandom()

    public fun random(length: Int = 12): String =
        buildString(length) { repeat(length) { append(CHARS[random.nextInt(CHARS.length)]) } }

    /** Id for a new note, branch, attribute, attachment or revision. */
    public fun newEntityId(): String = random(12)

    /** Unique id of one entity change. */
    public fun newChangeId(): String = random(12)

    /** This device's instance id; generate once and keep it. */
    public fun newInstanceId(): String = random(12)
}
