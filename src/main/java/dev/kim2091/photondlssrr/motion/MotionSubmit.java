package dev.kim2091.photondlssrr.motion;

/**
 * A submit that carries the {@link EntityMotion} key current when it was made, and its number among the
 * item and custom submits made under that key (-1 for model submits, whose parts are told apart by
 * identity).
 */
public interface MotionSubmit {
    long photonDlssRr$key();

    int photonDlssRr$ordinal();
}
